package com.shenzhenenergy.newplatform.identity.externalauth;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.operations.ManagementAudit;
import com.shenzhenenergy.newplatform.operations.OperationAudit;
import com.shenzhenenergy.newplatform.persistence.externalauth.ExternalAuthData;
import com.shenzhenenergy.newplatform.persistence.externalauth.ExternalIdentityRow;
import com.shenzhenenergy.newplatform.persistence.externalauth.InvestmentIdentityBinding;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 由认证管理员为已核对的投资登录名预置历史会话归属。
 */
@Service
public final class InvestmentIdentityBindingService {
    private static final Logger LOG = LoggerFactory.getLogger(InvestmentIdentityBindingService.class);
    private static final String CONNECTOR = "investment";
    private static final String ACTION = "INVESTMENT_IDENTITY_BIND";
    private final ExternalAuthData data;
    private final ManagementAudit audit;

    public InvestmentIdentityBindingService(ExternalAuthData data, ManagementAudit audit) {
        this.data = data;
        this.audit = audit;
    }

    public Result bind(Actor actor, String traceId, Request request) {
        long started = System.nanoTime();
        try {
            Result result = audit.record(actor, ACTION, "AUTH_CONNECTOR", CONNECTOR, () -> {
                AuthConfigurationService.admin(actor);
                var bindings = validate(request);
                // 与实际登录共用连接器事务锁，避免首次登录与预绑定争用主体。
                return data.locked("connector:" + CONNECTOR, () -> bind(bindings));
            }, ignored -> new OperationAudit.Target("AUTH_CONNECTOR", CONNECTOR, "投资账号批量绑定", null, null, "BUSINESS_RECORD"));
            LOG.info("investment_identity_bind outcome={} requestId={} traceId={} boundCount={} alreadyBoundCount={} skippedCount={} durationMs={}",
                    result.skippedCount() == 0 ? "SUCCESS" : "SKIPPED_ITEMS", actor.requestId(), traceId,
                    result.boundCount(), result.alreadyBoundCount(), result.skippedCount(),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            return result;
        } catch (RuntimeException error) {
            LOG.warn("investment_identity_bind outcome=FAILED requestId={} traceId={} errorCode={} durationMs={}",
                    actor.requestId(), traceId, error instanceof ApiException api ? api.code() : "INTERNAL_ERROR",
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            throw error;
        }
    }

    private Result bind(List<InvestmentIdentityBinding> bindings) {
        var connector = data.connector(CONNECTOR);
        if (connector == null || !connector.enabled || !"VALID".equals(connector.statusCd)) {
            throw new ApiException(409, "AUTH_CONNECTOR_DISABLED", "请先启用投资认证连接器");
        }
        if (!InvestmentAuthAdapter.usesCookieSession(connector)) {
            throw new ApiException(409, "AUTH_CONFIGURATION_CHANGED", "投资账号绑定须使用投资 Cookie 查人协议");
        }
        var rows = data.investmentBindingCandidates(connector.id, bindings);
        var newBindings = new ArrayList<ExternalIdentityRow>();
        var items = new ArrayList<Item>(rows.size());
        int alreadyBound = 0;
        for (var row : rows) {
            String outcome = row.outcome();
            if ("CREATABLE".equals(outcome)) {
                var binding = new ExternalIdentityRow();
                binding.id = Values.id();
                binding.connectorId = connector.id;
                binding.externalSubjectId = row.investmentLoginName();
                binding.platformUserId = row.platformUserId();
                binding.enabled = true;
                newBindings.add(binding);
                outcome = "BOUND";
            } else if ("ALREADY_BOUND".equals(outcome)) {
                alreadyBound++;
            }
            items.add(new Item(row.investmentLoginName(), row.platformUserId(), outcome));
        }
        data.insertPreboundIdentities(newBindings);
        return new Result(newBindings.size(), alreadyBound, items.size() - newBindings.size() - alreadyBound, items);
    }

    private List<InvestmentIdentityBinding> validate(Request request) {
        if (request == null || request.bindings() == null || request.bindings().isEmpty() || request.bindings().size() > 100) {
            throw new ApiException(400, "VALIDATION_FAILED", "每次提交 1 至 100 个投资账号");
        }
        var names = new HashSet<String>();
        for (var binding : request.bindings()) {
            if (binding == null || invalidIdentifier(binding.investmentLoginName(), 160)
                    || (binding.userHubUserId() != null && invalidIdentifier(binding.userHubUserId(), 240))) {
                throw new ApiException(400, "VALIDATION_FAILED", "投资登录名或用户中心 ID 格式不正确");
            }
            if (!names.add(binding.investmentLoginName())) {
                throw new ApiException(400, "VALIDATION_FAILED", "同一批次的投资登录名不能重复");
            }
        }
        return request.bindings();
    }

    private boolean invalidIdentifier(String value, int maxLength) {
        return value == null || value.isBlank() || value.length() > maxLength || !value.equals(value.strip())
                || value.chars().anyMatch(Character::isISOControl);
    }

    public record Request(List<InvestmentIdentityBinding> bindings) {
    }

    public record Item(String investmentLoginName, String platformUserId, String outcome) {
    }

    public record Result(int boundCount, int alreadyBoundCount, int skippedCount, List<Item> items) {
    }
}
