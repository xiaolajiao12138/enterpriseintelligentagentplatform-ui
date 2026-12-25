package com.shenzhenenergy.newplatform.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.ApiException;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 固定内部 HTTP 动作。每次调用的凭据仅在本进程内有效，用后立即作废。
 */
@Component
public class InternalScheduleHttpClient {
    public static final String PATH = "/internal/automation/attachment-migrations/";
    public static final String TICKET_HEADER = "X-Schedule-Ticket";
    public static final String TRIGGER_HEADER = "X-Schedule-Trigger";

    private final Environment environment;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().proxy(ProxySelector.of(null))
            .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(5)).build();
    private final ConcurrentHashMap<String, Invocation> tickets = new ConcurrentHashMap<>();

    public InternalScheduleHttpClient(Environment environment, ObjectMapper json) {
        this.environment = environment;
        this.json = json;
    }

    public String execute(String scheduleId, String triggerId) {
        var task = SystemAttachmentSchedules.find(scheduleId)
                .orElseThrow(() -> new ApiException(400, "UNKNOWN_HTTP_ACTION", "内部 HTTP 动作未登记"));
        int port = environment.getRequiredProperty("local.server.port", Integer.class);
        String basePath = environment.getProperty("spring.webflux.base-path", "").replaceAll("/+$", "");
        URI endpoint = URI.create("http://127.0.0.1:" + port + basePath + PATH + task.id());
        String ticket = UUID.randomUUID().toString();
        var request = HttpRequest.newBuilder(endpoint).header(TICKET_HEADER, ticket)
                .header(TRIGGER_HEADER, triggerId).POST(HttpRequest.BodyPublishers.noBody()).build();
        tickets.put(ticket, new Invocation(task.id(), triggerId));
        try {
            var reply = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (reply.statusCode() != 200) {
                var error = json.readTree(reply.body());
                String code = error == null ? "" : error.path("code").asText("");
                String summary = switch (code) {
                    case "ATTACHMENT_EMBEDDING_CONFIG_MISSING", "ATTACHMENT_EMBEDDING_CONFIG_INVALID" ->
                            "请检查后端 YAML 的 platform.knowledge.attachment-automation.embedding 配置";
                    case "ATTACHMENT_VISION_CONFIG_MISSING", "ATTACHMENT_VISION_CONFIG_INVALID" ->
                            "请检查后端 YAML 的 platform.knowledge.attachment-automation.vision 配置";
                    default -> "内部任务请求失败，HTTP " + reply.statusCode();
                };
                throw new ApiException(502, code.matches("[A-Z][A-Z0-9_]{0,79}") ? code : "SCHEDULE_HTTP_FAILED", summary);
            }
            Outcome result = json.readValue(reply.body(), Outcome.class);
            if (!result.successful()) throw new ApiException(502, "ATTACHMENT_AUTOMATION_FAILED", result.summary());
            return result.summary();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ApiException(503, "SCHEDULE_INTERRUPTED", "内部任务请求已中断");
        } catch (IOException ex) {
            throw new ApiException(502, "SCHEDULE_HTTP_UNAVAILABLE", "内部任务 HTTP 响应不可用");
        } finally {
            tickets.remove(ticket);
        }
    }

    /**
     * 在取得执行身份之前核销本次触发与计划绑定的一次性凭据。
     */
    public void consume(String scheduleId, String triggerId, String ticket) {
        if (ticket == null || triggerId == null || !tickets.remove(ticket, new Invocation(scheduleId, triggerId)))
            throw new ApiException(403, "SCHEDULE_TICKET_INVALID", "内部任务调用凭据无效");
    }

    public record Outcome(boolean successful, String summary) {
    }

    private record Invocation(String scheduleId, String triggerId) {
    }
}
