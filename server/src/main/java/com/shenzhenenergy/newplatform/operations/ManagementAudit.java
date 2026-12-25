package com.shenzhenenergy.newplatform.operations;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.operations.OperationAudit.Target;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 在已认证的管理入口记录业务提交后的结果，失败只附稳定业务码。
 */
@Service
public final class ManagementAudit {
    private static final Logger LOG = LoggerFactory.getLogger(ManagementAudit.class);
    private final OperationAuditService audit;

    public ManagementAudit(OperationAuditService audit) {
        this.audit = audit;
    }

    public <T> T record(Actor actor, String action, String type, String id, Supplier<T> work) {
        return record(actor, action, type, id, work, result -> new Target(type, id, null, null, null, null));
    }

    public <T> T record(Actor actor, String action, String type, String id, Supplier<T> work, Function<T, Target> target) {
        T result = withFailure(actor, action, type, work);
        write(actor, action, "", () -> OperationAudit.success(actor, target.apply(result)));
        return result;
    }

    public void run(Actor actor, String action, String type, String id, Runnable work) {
        record(actor, action, type, id, () -> {
            work.run();
            return null;
        });
    }

    /**
     * 保留业务异常及 HTTP 语义，在业务退出后补记失败。
     */
    public <T> T withFailure(Actor actor, String action, String type, Supplier<T> work) {
        try {
            return work.get();
        } catch (RuntimeException error) {
            failed(actor, action, type, error);
            throw error;
        }
    }

    public void success(Actor actor, String action, String type, String objectId) {
        write(actor, action, "", () -> OperationAudit.success(actor, new Target(type, objectId, null, null, null, null)));
    }

    public void failed(Actor actor, String action, String type, RuntimeException error) {
        failed(actor, action, type, error, "");
    }

    /**
     * 异步任务可关联服务端生成的执行标识。
     */
    public void failed(Actor actor, String action, String type, RuntimeException error, String executionId) {
        ApiException api = error instanceof ApiException e ? e : null;
        String code = api == null ? "INTERNAL_ERROR" : api.code();
        String outcome = api != null && api.status() == 403 ? "DENIED" : "FAILED";
        write(actor, action, executionId, () -> new OperationAudit(1, actor.displayName(),
                new Target(type, null, null, null, null, null), null, null, null, null, null, null, null, outcome, code));
    }

    private void write(Actor actor, String action, String executionId, Supplier<OperationAudit> operation) {
        try {
            audit.afterBusiness(actor, action, operation.get(), executionId);
        } catch (RuntimeException error) {
            LOG.warn("管理操作审计写入失败 requestId={} action={} errorType={}", actor.requestId(), action,
                    error.getClass().getSimpleName());
        }
    }
}
