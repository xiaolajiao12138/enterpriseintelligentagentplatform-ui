package com.shenzhenenergy.newplatform.integration.gims;

import com.shenzhenenergy.newplatform.integration.gims.common.context.CallerContext;
import com.shenzhenenergy.newplatform.integration.gims.common.error.AgentPlatformErrorCode;
import com.shenzhenenergy.newplatform.integration.gims.common.error.AgentPlatformException;
import org.slf4j.Logger;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.Exceptions;

import java.util.Arrays;
import java.util.Map;
import java.util.Locale;
import java.util.concurrent.TimeoutException;

/**
 * Agent Service 出站调用诊断工具，统一输出结构化失败摘要和完整 DEBUG 载荷。
 */
public final class OutboundCallDiagnostics {

    private static final int MAX_SUMMARY_MESSAGE_LENGTH = 500;

    private OutboundCallDiagnostics() {
        // 工具类不允许实例化。
    }

    /**
     * 创建一次 HTTP 出站调用的诊断上下文。
     *
     * @param log        调用方 Logger。
     * @param downstream 下游服务或系统名称。
     * @param path       请求路径。
     * @return 可继续补充操作名和链路上下文的诊断对象。
     */
    public static HttpCall http(Logger log, String downstream, String path) {
        return new HttpCall(log, downstream, path);
    }

    /**
     * 创建一次模型出站调用的诊断上下文。
     *
     * @param log       调用方 Logger。
     * @param modelName 模型 Bean 或实现名称。
     * @return 模型调用诊断对象。
     */
    public static ModelCall model(Logger log, String modelName) {
        return new ModelCall(log, modelName);
    }

    /**
     * 提取适合写入降级原因的标准错误码。
     */
    public static String errorCode(Throwable error) {
        return inspect(error, "downstream").errorCode();
    }

    /**
     * HTTP 出站调用诊断对象，每次业务请求单独创建，避免跨请求串扰。
     */
    public static final class HttpCall {

        private final Logger log;
        private final String downstream;
        private final String path;
        private String operation = "HTTP call";
        private String outcome = "PROPAGATED";
        private CallerContext context = new CallerContext("", "", "", "", "");

        private HttpCall(Logger log, String downstream, String path) {
            this.log = log;
            this.downstream = text(downstream);
            this.path = text(path);
        }

        /**
         * 设置本次调用的业务操作名称。
         */
        public HttpCall operation(String value) {
            this.operation = text(value);
            return this;
        }

        /**
         * 设置允许输出的 trace、request、run、tenant、user 上下文。
         */
        public HttpCall context(CallerContext value) {
            this.context = value == null ? new CallerContext("", "", "", "", "") : value;
            return this;
        }

        /**
         * 标记失败后会进入降级分支。
         */
        public HttpCall downgraded() {
            this.outcome = "DEGRADED";
            return this;
        }

        /**
         * DEBUG 输出完整业务请求体；凭据字段递归替换为 REDACTED。
         */
        public void debugRequest(Object body) {
            if (!log.isDebugEnabled()) {
                return;
            }
            log.debug("出站 HTTP 完整请求: downstream={}, operation={}, method=POST, path={}, "
                            + "tenantId={}, userId={}, traceId={}, requestId={}, runId={}, body={}",
                    downstream, operation, path, context.tenantId(), context.userId(),
                    context.traceId(), context.requestId(), context.runId(),
                    OutboundLogPayloadFormatter.format(body));
        }

        /**
         * DEBUG 输出解析前的完整下游错误响应体。
         */
        public void debugErrorResponse(int httpStatus, String responseBody) {
            if (!log.isDebugEnabled()) {
                return;
            }
            log.debug("出站 HTTP 完整错误响应: downstream={}, operation={}, method=POST, path={}, "
                            + "httpStatus={}, traceId={}, requestId={}, runId={}, body={}",
                    downstream, operation, path, httpStatus, context.traceId(),
                    context.requestId(), context.runId(),
                    OutboundLogPayloadFormatter.formatText(responseBody));
        }

        /**
         * WARN 输出结构化失败、原因和完整异常栈。
         */
        public void warnFailure(Throwable error) {
            logFailure(false, error);
        }

        /**
         * ERROR 输出结构化失败摘要，并在 DEBUG 附带完整异常和可用响应体。
         */
        public void errorFailure(Throwable error) {
            logFailure(true, error);
        }

        private void logFailure(boolean errorLevel, Throwable error) {
            FailureDetails failure = inspect(error, downstream);
            String template = "出站调用失败: downstream={}, operation={}, method=POST, path={}, outcome={}, "
                    + "httpStatus={}, errorCode={}, reason={}, traceId={}, requestId={}, runId={}, errorType={}";
            Object[] arguments = new Object[]{
                    downstream, operation, path, outcome, failure.httpStatus(), failure.errorCode(),
                    failure.message(), context.traceId(), context.requestId(), context.runId(), failure.errorType()
            };
            Object[] errorArguments = Arrays.copyOf(arguments, arguments.length + 1);
            errorArguments[arguments.length] = error;
            if (errorLevel) {
                log.error(template, errorArguments);
            } else {
                log.warn(template, errorArguments);
            }
            debugHttpFailure(this, error);
        }
    }

    /**
     * 模型出站调用诊断对象，只记录安全摘要和失败信息。
     */
    public static final class ModelCall {

        private final Logger log;
        private final String modelName;
        private String operation = "ChatModel";

        private ModelCall(Logger log, String modelName) {
            this.log = log;
            this.modelName = text(modelName);
        }

        /**
         * 设置模型调用来源和同步/流式操作名。
         */
        public ModelCall operation(String value) {
            this.operation = text(value);
            return this;
        }

        /**
         * INFO 输出模型请求的角色、指纹和规则标记，不记录 Prompt 或消息正文。
         */
        public void infoRequestSummary(Map<String, Object> summary) {
            log.info("模型出站请求安全摘要: model={}, operation={}, summary={}",
                    modelName, operation, summary == null ? Map.of() : summary);
        }

        /**
         * INFO 输出模型响应的耗时和 Markdown 结构统计，不记录模型响应正文。
         */
        public void infoResponseSummary(long durationMillis, Map<String, Object> summary) {
            log.info("模型出站响应安全摘要: model={}, operation={}, durationMs={}, summary={}",
                    modelName, operation, durationMillis, summary == null ? Map.of() : summary);
        }

        /**
         * WARN 输出模型失败摘要、原因和完整异常栈。
         */
        public void warnFailure(Throwable error) {
            FailureDetails failure = inspect(error, "model");
            log.warn("模型出站调用失败: model={}, operation={}, httpStatus={}, errorCode={}, "
                            + "reason={}, errorType={}",
                    modelName, operation, failure.httpStatus(), failure.errorCode(),
                    failure.message(), failure.errorType(), error);
            debugModelFailure(this, error);
        }
    }

    private static void debugHttpFailure(HttpCall call, Throwable error) {
        if (!call.log.isDebugEnabled()) {
            return;
        }
        String responseBody = responseBody(error);
        String fullMessage = error == null ? "" : text(error.getMessage());
        call.log.debug("出站调用完整失败详情: downstream={}, operation={}, path={}, traceId={}, requestId={}, "
                        + "runId={}, errorResponseBody={}, errorMessage={}",
                call.downstream, call.operation, call.path,
                call.context.traceId(), call.context.requestId(), call.context.runId(),
                OutboundLogPayloadFormatter.formatText(responseBody),
                OutboundLogPayloadFormatter.formatText(fullMessage), error);
    }

    private static void debugModelFailure(ModelCall call, Throwable error) {
        if (!call.log.isDebugEnabled()) {
            return;
        }
        String responseBody = responseBody(error);
        String fullMessage = error == null ? "" : text(error.getMessage());
        call.log.debug("模型出站完整失败详情: model={}, operation={}, errorResponseBody={}, errorMessage={}",
                call.modelName, call.operation,
                OutboundLogPayloadFormatter.formatText(responseBody),
                OutboundLogPayloadFormatter.formatText(fullMessage), error);
    }

    private static FailureDetails inspect(Throwable error, String downstream) {
        Throwable root = error == null ? null : Exceptions.unwrap(error);
        AgentPlatformException platformError = findCause(root, AgentPlatformException.class);
        if (platformError != null) {
            return new FailureDetails(httpStatus(platformError), platformError.errorCode().name(),
                    summary(platformError.getMessage()), errorType(root));
        }
        WebClientResponseException responseError = findCause(root, WebClientResponseException.class);
        if (responseError != null) {
            return new FailureDetails(String.valueOf(responseError.getStatusCode().value()),
                    AgentPlatformErrorCode.DOWNSTREAM_UNAVAILABLE.name(),
                    summary(responseError.getStatusText()), errorType(root));
        }
        if (findCause(root, TimeoutException.class) != null || containsTimeout(root)) {
            return new FailureDetails("", AgentPlatformErrorCode.TIMEOUT.name(),
                    text(downstream) + " 调用超时", errorType(root));
        }
        if (findCause(root, WebClientRequestException.class) != null) {
            return new FailureDetails("", AgentPlatformErrorCode.DOWNSTREAM_UNAVAILABLE.name(),
                    text(downstream) + " 当前不可用", errorType(root));
        }
        return new FailureDetails("", AgentPlatformErrorCode.DOWNSTREAM_UNAVAILABLE.name(),
                summary(root == null ? "未知异常" : root.getMessage()), errorType(root));
    }

    private static String responseBody(Throwable error) {
        WebClientResponseException responseError = findCause(error, WebClientResponseException.class);
        return responseError == null ? "" : text(responseError.getResponseBodyAsString());
    }

    private static <T extends Throwable> T findCause(Throwable error, Class<T> type) {
        Throwable current = error;
        while (current != null) {
            if (type.isInstance(current)) {
                return type.cast(current);
            }
            current = current.getCause();
        }
        return null;
    }

    private static String httpStatus(AgentPlatformException error) {
        Object value = error.details().get("httpStatus");
        return value == null ? "" : summary(String.valueOf(value));
    }

    private static boolean containsTimeout(Throwable error) {
        return error != null && error.getMessage() != null
                && error.getMessage().toLowerCase(Locale.ROOT).contains("timeout");
    }

    private static String errorType(Throwable error) {
        return error == null ? "" : error.getClass().getSimpleName();
    }

    private static String summary(String value) {
        String safe = OutboundLogPayloadFormatter.formatText(text(value))
                .replace('\r', ' ').replace('\n', ' ').replace('\t', ' ').trim();
        return safe.length() <= MAX_SUMMARY_MESSAGE_LENGTH
                ? safe : safe.substring(0, MAX_SUMMARY_MESSAGE_LENGTH);
    }

    private static String text(String value) {
        return value == null ? "" : value;
    }

    private record FailureDetails(
            String httpStatus,
            String errorCode,
            String message,
            String errorType
    ) {
    }
}
