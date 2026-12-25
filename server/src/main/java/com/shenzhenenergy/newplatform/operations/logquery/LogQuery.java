package com.shenzhenenergy.newplatform.operations.logquery;

import com.shenzhenenergy.newplatform.core.ApiException;
import org.springframework.util.MultiValueMap;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

record LogQuery(Mode mode, int limit, long startLine, long endLine, String cursor, Filters filters) {
    private static final Set<String> SCALARS = Set.of("mode", "limit", "startLine", "endLine", "cursor", "format",
            "match", "ignoreCase", "before", "after", "since", "until", "logger", "requestId", "traceId", "taskId");
    private static final Set<String> LISTS = Set.of("q", "exclude", "level");
    private static final Set<String> LEVELS = Set.of("TRACE", "DEBUG", "INFO", "WARN", "ERROR", "FATAL");
    private static final Pattern HEADER = Pattern.compile(
            "^(\\S+)\\h+(TRACE|DEBUG|INFO|WARN|ERROR|FATAL)\\h+\\S+\\h+---(?:\\h+\\[[^\\r\\n\\]]*\\])*\\h+(\\S+)\\h*:");
    private static final Pattern IDS = Pattern.compile(
            "(?:^|[\\s,{;])\"?(requestId|traceId|taskId)\"?\\h*[:=]\\h*\"?([^\\s,;\"}\\]]+)");

    static LogQuery parse(MultiValueMap<String, String> params) {
        params.forEach((name, values) -> {
            int maxItems = LISTS.contains(name) ? 5 : SCALARS.contains(name) ? 1 : 0;
            int maxLength = "cursor".equals(name) ? 1024 : 256;
            if (values.size() > maxItems || values.stream().anyMatch(v -> v == null || v.isBlank()
                    || v.length() > maxLength || v.chars().anyMatch(Character::isISOControl))) throw invalid();
        });
        try {
            Mode mode = Mode.valueOf(value(params, "mode", "tail").toUpperCase(Locale.ROOT));
            int limit = (int) number(params, "limit", 200, 1, 1000);
            long start = number(params, "startLine", 0, 1, Long.MAX_VALUE);
            long end = number(params, "endLine", 0, 1, Long.MAX_VALUE);
            String cursor = value(params, "cursor", "");
            if ((mode == Mode.RANGE && (start == 0 || end < start))
                    || (mode != Mode.RANGE && (start != 0 || end != 0))
                    || (mode == Mode.FOLLOW && cursor.isEmpty())) throw invalid();

            boolean count = option(params, "format", "lines", "count");
            boolean any = option(params, "match", "all", "any");
            boolean ignoreCase = option(params, "ignoreCase", "false", "true");
            int before = (int) number(params, "before", 0, 0, 20);
            int after = (int) number(params, "after", 0, 0, 20);
            Instant since = timestamp(params.getFirst("since"));
            Instant until = timestamp(params.getFirst("until"));
            List<String> levels = params.getOrDefault("level", List.of()).stream()
                    .map(level -> level.toUpperCase(Locale.ROOT)).distinct().sorted().toList();
            if (!LEVELS.containsAll(levels) || (since != null && until != null && !since.isBefore(until)))
                throw invalid();
            var filters = new Filters(count, any, ignoreCase, count ? 0 : before, count ? 0 : after, since, until,
                    keywords(params, "q", ignoreCase), keywords(params, "exclude", ignoreCase), levels,
                    value(params, "logger", ""), value(params, "requestId", ""), value(params, "traceId", ""),
                    value(params, "taskId", ""));
            return new LogQuery(mode, limit, start, end, cursor, filters);
        } catch (IllegalArgumentException | DateTimeParseException error) {
            throw invalid();
        }
    }

    static ApiException invalid() {
        return new ApiException(400, "LOG_QUERY_INVALID", "日志查询参数或游标无效");
    }

    private static boolean option(MultiValueMap<String, String> params, String name, String first, String second) {
        String option = value(params, name, first);
        if (option.equals(first)) return false;
        if (option.equals(second)) return true;
        throw invalid();
    }

    private static long number(MultiValueMap<String, String> params, String name, long defaultValue, long min, long max) {
        String raw = params.getFirst(name);
        if (raw == null) return defaultValue;
        long value = Long.parseLong(raw);
        if (value < min || value > max) throw invalid();
        return value;
    }

    private static String value(MultiValueMap<String, String> params, String name, String defaultValue) {
        String value = params.getFirst(name);
        return value == null ? defaultValue : value;
    }

    private static Instant timestamp(String value) {
        return value == null ? null : OffsetDateTime.parse(value).toInstant();
    }

    private static List<String> keywords(MultiValueMap<String, String> params, String name, boolean ignoreCase) {
        return params.getOrDefault(name, List.of()).stream()
                .map(value -> ignoreCase ? value.toLowerCase(Locale.ROOT) : value).distinct().sorted().toList();
    }

    enum Mode {TAIL, HEAD, RANGE, FOLLOW}

    record Filters(boolean count, boolean any, boolean ignoreCase, int before, int after, Instant since, Instant until,
                   List<String> includes, List<String> excludes, List<String> levels, String logger,
                   String requestId, String traceId, String taskId) {
        boolean matches(String text) {
            String comparable = ignoreCase ? text.toLowerCase(Locale.ROOT) : text;
            if (!includes.isEmpty() && !(any ? includes.stream().anyMatch(comparable::contains)
                    : includes.stream().allMatch(comparable::contains))) return false;
            if (excludes.stream().anyMatch(comparable::contains)) return false;
            if (since != null || until != null || !levels.isEmpty() || !logger.isEmpty()) {
                var header = HEADER.matcher(text);
                if (!header.find() || (!levels.isEmpty() && !levels.contains(header.group(2)))
                        || (!logger.isEmpty() && !header.group(3).contains(logger))) return false;
                if (since != null || until != null) {
                    Instant timestamp;
                    try {
                        timestamp = OffsetDateTime.parse(header.group(1)).toInstant();
                    } catch (DateTimeParseException error) {
                        return false;
                    }
                    if ((since != null && timestamp.isBefore(since))
                            || (until != null && !timestamp.isBefore(until))) return false;
                }
            }
            boolean request = requestId.isEmpty();
            boolean trace = traceId.isEmpty();
            boolean task = taskId.isEmpty();
            if (request && trace && task) return true;
            var identifiers = IDS.matcher(text);
            while (identifiers.find()) {
                switch (identifiers.group(1)) {
                    case "requestId" -> request |= requestId.equals(identifiers.group(2));
                    case "traceId" -> trace |= traceId.equals(identifiers.group(2));
                    case "taskId" -> task |= taskId.equals(identifiers.group(2));
                }
                if (request && trace && task) return true;
            }
            return false;
        }
    }
}
