package com.shenzhenenergy.newplatform.operations.logquery;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.ApiException;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.server.RequestPredicates;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

@Configuration(proxyBeanMethods = false)
class LogQueryConfiguration {
    private static final Logger LOG = LoggerFactory.getLogger(LogQueryConfiguration.class);
    private static final String PREFIX = "platform.operations.log-query.";
    private static final String KEY_HEADER = "X-Internal-Log-Key";
    private static final int MAX_READERS = 4;
    private static final Pattern ROUTE_PATH = Pattern.compile("/[A-Za-z0-9_-]+(?:/[A-Za-z0-9_-]+)*");
    private static final Set<String> RESERVED = Set.of("api", "auth", "actuator", "error");
    private final Semaphore readers = new Semaphore(MAX_READERS);
    private Scheduler workers;

    private static RouterFunction<ServerResponse> invalidConfiguration(String field) {
        LOG.warn("event=LOG_QUERY_CONFIGURATION_INVALID field={}", field);
        return request -> Mono.empty();
    }

    private static ApiException busy() {
        return new ApiException(429, "LOG_QUERY_BUSY", "日志查询并发已满，请稍后重试");
    }

    private static long elapsed(long started) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }

    @Bean
    RouterFunction<ServerResponse> serviceLogQueryRoute(Environment environment, ObjectMapper json) {
        if (!Boolean.parseBoolean(environment.getProperty(PREFIX + "enabled", "false"))) return request -> Mono.empty();
        String key = environment.getProperty(PREFIX + "key", "");
        String route = environment.getProperty(PREFIX + "path", "");
        String filename = environment.getProperty(PREFIX + "file", "");
        Path file;
        try {
            file = Path.of(filename);
        } catch (InvalidPathException error) {
            return invalidConfiguration("file");
        }
        if (key.isBlank() || !key.equals(key.strip()) || key.length() > 512
                || key.chars().anyMatch(Character::isISOControl)) return invalidConfiguration("key");
        if (route.length() > 256 || !ROUTE_PATH.matcher(route).matches()
                || RESERVED.contains(route.substring(1).split("/", 2)[0])) return invalidConfiguration("path");
        if (!file.isAbsolute()) return invalidConfiguration("file");
        var reader = new LogFileQuery(file.normalize(), key, json);
        byte[] expectedKey = LogQueryCursors.digest(key);
        workers = Schedulers.newBoundedElastic(MAX_READERS, 1, "service-log-query");
        LOG.info("event=LOG_QUERY_ENABLED path={}", route);
        return RouterFunctions.route(RequestPredicates.GET(route), request -> handle(request, expectedKey, reader));
    }

    @PreDestroy
    void close() {
        if (workers != null) workers.dispose();
    }

    private Mono<ServerResponse> handle(ServerRequest request, byte[] expectedKey, LogFileQuery reader) {
        String requestId = (String) request.attribute("requestId").orElseGet(() -> UUID.randomUUID().toString());
        String traceId = (String) request.attribute("traceId").orElse(requestId);
        long started = System.nanoTime();
        return Mono.defer(() -> {
                    var keys = request.headers().header(KEY_HEADER);
                    if (keys.size() != 1 || !MessageDigest.isEqual(expectedKey, LogQueryCursors.digest(keys.getFirst()))) {
                        throw new ApiException(401, "LOG_QUERY_KEY_INVALID", "内部日志查询密钥无效");
                    }
                    LogQuery query = LogQuery.parse(request.queryParams());
                    if (!readers.tryAcquire()) throw busy();
                    return Mono.fromCallable(() -> reader.query(query)).subscribeOn(workers)
                            .doFinally(signal -> readers.release())
                            .onErrorMap(RejectedExecutionException.class, error -> busy())
                            .flatMap(result -> {
                                // 追读通常持续轮询，正常空轮询由代理访问记录覆盖。
                                if (query.mode() != LogQuery.Mode.FOLLOW || result.limitedBy() != null) {
                                    LOG.debug("event=LOG_QUERY_COMPLETED requestId={} traceId={} mode={} matches={} scannedBytes={} limitedBy={} elapsedMs={}",
                                            requestId, traceId, query.mode(), result.matches(), result.scannedBytes(),
                                            result.limitedBy(), elapsed(started));
                                }
                                return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore())
                                        .bodyValue(result.body());
                            });
                }).onErrorResume(ApiException.class, error -> failure(error, requestId, traceId, started))
                .onErrorResume(Exception.class, error -> {
                    LOG.error("event=LOG_QUERY_UNEXPECTED requestId={} traceId={} errorType={}",
                            requestId, traceId, error.getClass().getSimpleName());
                    return failure(new ApiException(500, "LOG_QUERY_FAILED", "日志查询失败"),
                            requestId, traceId, started);
                });
    }

    private Mono<ServerResponse> failure(ApiException error, String requestId, String traceId, long started) {
        var event = error.status() >= 500 ? LOG.atWarn() : LOG.atDebug();
        event.log("event=LOG_QUERY_REJECTED requestId={} traceId={} status={} code={} elapsedMs={}",
                requestId, traceId, error.status(), error.code(), elapsed(started));
        return ServerResponse.status(error.status()).contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore())
                .bodyValue(Map.of("code", error.code(), "message", error.getMessage(), "requestId", requestId, "traceId", traceId));
    }
}
