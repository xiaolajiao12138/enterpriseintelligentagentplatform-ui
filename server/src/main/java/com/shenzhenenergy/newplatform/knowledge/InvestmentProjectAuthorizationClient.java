package com.shenzhenenergy.newplatform.knowledge;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.integration.gims.AgentExternalApiClient;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.GetPermissionLogicResponse;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.GetProjectCodeAndNameItem;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.GetProjectCodeAndNameResponse;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.PermissionLogicParamStructure;
import com.shenzhenenergy.newplatform.persistence.identity.IdentityData;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeoutException;

/**
 * 投资知识策略的领域适配器。
 *
 * <p>GIMS 的 HTTP、签名、超时和 DTO 由统一的 {@link AgentExternalApiClient}
 * 负责；本类只把外部契约转换成平台权限模型，避免每个策略重复对接 GIMS。</p>
 */
@Component
public class InvestmentProjectAuthorizationClient {
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);
    private final AgentExternalApiClient gims;
    private final IdentityData identities;
    private final String enumItem;
    private final int projectCodeType;

    public InvestmentProjectAuthorizationClient(
            AgentExternalApiClient gims,
            IdentityData identities,
            @Value("${platform.investment-permission.enum-item:0}") String enumItem,
            @Value("${platform.investment-permission.project-code-type:1}") String projectCodeType) {
        this.gims = gims;
        this.identities = identities;
        this.enumItem = supportedEnumItem(enumItem);
        this.projectCodeType = parseProjectCodeType(projectCodeType);
    }

    /**
     * 查询当前平台主体在 GIMS 中拥有的项目编码。
     */
    public ProjectAuthorization list(Actor actor) {
        if (actor == null || actor.userId() == null || actor.userId().isBlank()) {
            throw new ApiException(401, "UNAUTHENTICATED", "当前用户身份不可用于项目授权查询");
        }
        return listByUserName(userName(actor));
    }

    /**
     * 定时采集与该批次的索引任务都使用固定的 GIMS 账号。
     */
    public ProjectAuthorization listForScheduledInvestment() {
        return listByUserName("v_liyu");
    }

    private ProjectAuthorization listByUserName(String userName) {
        PermissionLogicParamStructure request = new PermissionLogicParamStructure();
        request.enumItem = enumItem;
        request.userName = userName;
        GetPermissionLogicResponse response = block(
                gims.getPermissionLogic(request, REQUEST_TIMEOUT),
                "PROJECT_AUTH");
        if (response == null || !Long.valueOf(200L).equals(response.code) || response.result == null) {
            throw invalid("投资平台权限接口返回格式无效");
        }
        Set<String> projects = new LinkedHashSet<>();
        for (String project : response.result) {
            if (project == null || project.isBlank()) throw invalid("投资平台权限接口返回了空项目编码");
            projects.add(project.strip());
        }
        return new ProjectAuthorization(projects, java.time.Instant.now());
    }

    /**
     * 按 GIMS 项目编码接口补齐项目名称。
     * code 为空时显式发送空参数，保持旧客户端的全量查询语义。
     */
    public List<ProjectCode> getProjectCodeAll(Collection<String> codes) {
        List<String> normalized = codes == null ? List.of() : codes.stream()
                .filter(value -> value != null && !value.isBlank())
                .map(String::strip)
                .distinct()
                .toList();
        GetProjectCodeAndNameResponse response = block(
                gims.getProjectCodeAll(normalized, projectCodeType, REQUEST_TIMEOUT),
                "PROJECT_CATALOG");
        if (response == null || !Long.valueOf(200L).equals(response.code)) {
            throw invalid("投资平台项目编码接口返回格式无效");
        }
        if (response.list == null) return List.of();
        List<ProjectCode> result = new ArrayList<>();
        for (GetProjectCodeAndNameItem item : response.list) {
            if (item == null || item.code == null || item.code.isBlank()
                    || item.projectName == null || item.projectName.isBlank()) {
                throw invalid("投资平台项目编码接口返回了无效项目");
            }
            result.add(new ProjectCode(item.code.strip(), item.projectName.strip()));
        }
        return List.copyOf(result);
    }

    private String userName(Actor actor) {
        if (actor.apiKey()) {
            throw new ApiException(424, "PROJECT_AUTH_IDENTITY_UNAVAILABLE", "API Key 没有可用于投资平台的 userName");
        }
        return identities.findUser(actor.userId())
                .map(user -> Values.text(user.data(), "userName").strip())
                .filter(value -> !value.isBlank())
                .orElseThrow(() -> new ApiException(424, "PROJECT_AUTH_IDENTITY_UNAVAILABLE", "当前用户缺少投资平台 userName"));
    }

    private <T> T block(Mono<T> operation, String area) {
        try {
            return operation.block(REQUEST_TIMEOUT);
        } catch (ApiException error) {
            throw error;
        } catch (RuntimeException error) {
            for (Throwable cause = error; cause != null; cause = cause.getCause()) {
                if (cause instanceof TimeoutException) {
                    throw new ApiException(504, area + "_TIMEOUT", "投资平台接口请求超时");
                }
            }
            throw new ApiException(503, area + "_UNAVAILABLE", "投资平台接口暂不可用");
        }
    }

    private static String supportedEnumItem(String value) {
        String normalized = value == null || value.isBlank() ? "0" : value.strip();
        if (!Set.of("0", "1", "2").contains(normalized)) {
            throw new IllegalArgumentException("投资项目权限 enumItem 仅支持0、1、2");
        }
        return normalized;
    }

    private static int parseProjectCodeType(String value) {
        String normalized = value == null || value.isBlank() ? "1" : value.strip();
        try {
            return Integer.parseInt(normalized);
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("GIMS 项目编码 type 必须是整数");
        }
    }

    private static ApiException invalid(String message) {
        return new ApiException(502, "PROJECT_AUTH_INVALID_RESPONSE", message);
    }
}
