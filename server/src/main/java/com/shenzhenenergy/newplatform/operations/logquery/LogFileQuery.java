package com.shenzhenenergy.newplatform.operations.logquery;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.operations.logquery.LogQuery.Mode;
import com.shenzhenenergy.newplatform.operations.logquery.LogQueryCursors.Phase;
import com.shenzhenenergy.newplatform.operations.logquery.LogQueryCursors.Position;

import java.io.EOFException;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * 当前服务日志的只读查询，以文件和响应字节预算为边界。
 */
final class LogFileQuery {
    private static final int MAX_SCAN_BYTES = 8 * 1024 * 1024;
    private static final int MAX_CONTEXT_BYTES = 1024 * 1024;
    private static final int MAX_RESPONSE_LINE_BYTES = 1024 * 1024 - 8192;
    private static final String REDACTED = "[REDACTED]";
    private static final Pattern RAW_HEADER = Pattern.compile(
            "(?i)(?<![\\w-])((?:authorization|proxy-authorization|cookie|set-cookie|x-internal-log-key)\\h*[:=]\\h*+)(?![\"'])[^\\r\\n]+");
    private static final Pattern CREDENTIAL_FIELD = Pattern.compile(
            "(?i)(?<![\\w-])((?:[\"'])?(?:authorization|proxy-authorization|cookie|set-cookie|x-internal-log-key"
                    + "|credentials?|[\\w-]{0,64}(?:password|passwd|secret|token|api[_-]?key|access[_-]?key|private[_-]?key))"
                    + "[\"']?\\h*[:=]\\h*)(?:\"(?:[^\"\\\\]++|\\\\.)*+(?:\"|$)"
                    + "|'(?:[^'\\\\]++|\\\\.)*+(?:'|$)|[^\\s,;&\"'}\\]]++)");
    private static final Pattern AUTH_VALUE = Pattern.compile("(?i)\\b((?:bearer|basic)\\h+)[a-z0-9._~+/-]+=*");
    private static final Pattern URL_CREDENTIAL = Pattern.compile("(://)[^/\\s@]+:[^/\\s@]+@");
    private final Path file;
    private final String secret;
    private final ObjectMapper json;
    private final LogQueryCursors cursors;

    LogFileQuery(Path file, String secret, ObjectMapper json) {
        this.file = file;
        this.secret = secret;
        this.json = json;
        this.cursors = new LogQueryCursors(secret, json);
    }

    QueryResult query(LogQuery query) {
        try {
            String generation = generation();
            try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                long size = channel.size();
                checkGeneration(generation, size);
                QueryResult result = scan(channel, query, generation, size);
                checkGeneration(generation, size);
                return result;
            }
        } catch (EOFException error) {
            throw LogQueryCursors.stale();
        } catch (IOException | SecurityException error) {
            throw new ApiException(503, "LOG_SOURCE_UNAVAILABLE", "当前服务日志文件不可读");
        }
    }

    private QueryResult scan(FileChannel channel, LogQuery query, String generation, long size) throws IOException {
        boolean reverse = query.mode() == Mode.TAIL;
        boolean follow = query.mode() == Mode.FOLLOW;
        boolean range = query.mode() == Mode.RANGE;
        String fingerprint = cursors.fingerprint(query);
        long snapshot = size;
        Position start = reverse ? new Position(size, 0, Phase.TAIL_END) : new Position(0, 1, Phase.LINE_START);
        int trailing = 0;
        if (!query.cursor().isEmpty()) {
            var cursor = cursors.read(query, generation, size, fingerprint);
            start = cursor.position();
            trailing = cursor.pendingContext();
            if (!follow) snapshot = cursor.snapshotSize();
        }

        var filters = query.filters();
        int preceding = reverse ? filters.after() : filters.before();
        int following = reverse ? filters.before() : filters.after();
        var recent = new ArrayDeque<LogLineScan.Line>(preceding);
        int contextBytes = seedContext(channel, snapshot, reverse, start, preceding, recent);
        var scanner = new LogLineScan(channel, snapshot, reverse, start, MAX_SCAN_BYTES - contextBytes);
        var page = new Page(json, filters.count());
        Position resume = null;
        int resumeContext = 0;
        boolean matchLimitReached = false;
        boolean sourceEnded = false;

        while ((!matchLimitReached || trailing > 0)
                && (!range || scanner.position().line() <= query.endLine() || trailing > 0)) {
            Position previous = scanner.position();
            var raw = scanner.next();
            if (raw == null) {
                sourceEnded = true;
                break;
            }
            var line = sanitize(raw);
            boolean inRange = !range || (previous.line() >= query.startLine() && previous.line() <= query.endLine());
            boolean matched = inRange && filters.matches(line.text());
            if (matched && !matchLimitReached) {
                if (!page.add(line, true)) {
                    resume = previous;
                    resumeContext = trailing;
                    break;
                }
                page.matches++;
                for (var context : recent) page.add(context, false);
                trailing = following;
                matchLimitReached = !filters.count() && page.matches == query.limit();
            } else if (trailing > 0) {
                boolean added = page.add(line, false);
                // 补齐上下文时遇到的额外命中，留给下一页计数。
                if ((matched || !added) && resume == null) {
                    resume = previous;
                    resumeContext = trailing;
                }
                if (!added) break;
                trailing--;
            }
            if (preceding > 0) {
                if (recent.size() == preceding) recent.removeFirst();
                recent.addLast(line);
            }
        }

        boolean pausedAtPageLimit = resume != null;
        if (!pausedAtPageLimit) {
            resume = scanner.position();
            resumeContext = trailing;
        }
        boolean resumeInSnapshot = reverse ? resume.offset() > 0 : resume.offset() < snapshot;
        boolean more = (scanner.blocked() || (pausedAtPageLimit || matchLimitReached && !sourceEnded) && resumeInSnapshot)
                && (!range || resume.line() <= query.endLine() || resumeContext > 0);
        if (page.limitedBy == null && scanner.blocked()) page.limitedBy = "SCAN_BYTES";

        var body = new LinkedHashMap<String, Object>();
        body.put("instanceId", cursors.instance());
        body.put("matchedCount", page.matches);
        body.put("hasMore", more);
        if (!filters.count()) body.put("lines", page.lines.values());
        if (page.limitedBy != null) body.put("limitedBy", page.limitedBy);
        if (follow) {
            body.put("followCursor", cursors.issue(generation, Mode.FOLLOW, fingerprint, size, resume, resumeContext));
        } else if (more) {
            body.put("nextCursor", cursors.issue(generation, query.mode(), fingerprint, snapshot, resume, resumeContext));
        }
        Long followStart = scanner.completeTailEnd();
        if (reverse && followStart != null && !filters.count()) {
            body.put("followCursor", cursors.issue(generation, Mode.FOLLOW, fingerprint, size,
                    new Position(followStart, 1, Phase.LINE_START), 0));
        }
        return new QueryResult(json.writeValueAsBytes(body), page.matches,
                contextBytes + scanner.scannedBytes(), page.limitedBy);
    }

    private int seedContext(FileChannel channel, long snapshot, boolean reverse, Position start, int preceding,
                            Deque<LogLineScan.Line> recent) throws IOException {
        if (preceding == 0 || start.phase() != Phase.LINE_START) return 0;
        var side = new LogLineScan(channel, snapshot, !reverse, start, MAX_CONTEXT_BYTES);
        while (recent.size() < preceding) {
            var context = side.next();
            if (context == null) break;
            recent.addFirst(sanitize(context));
        }
        return side.scannedBytes();
    }

    private String generation() throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile()) throw new IOException();
        return HexFormat.of().formatHex(LogQueryCursors.digest(attributes.fileKey() + "\n" + attributes.creationTime()));
    }

    private void checkGeneration(String expected, long size) throws IOException {
        if (!expected.equals(generation()) || Files.size(file) < size) throw LogQueryCursors.stale();
    }

    private LogLineScan.Line sanitize(LogLineScan.Line line) {
        if (line.truncated()) return line;
        String text = RAW_HEADER.matcher(line.text()).replaceAll("$1" + REDACTED);
        text = CREDENTIAL_FIELD.matcher(text).replaceAll("$1" + REDACTED);
        text = AUTH_VALUE.matcher(text).replaceAll("$1" + REDACTED);
        text = URL_CREDENTIAL.matcher(text).replaceAll("$1" + REDACTED + "@");
        return new LogLineScan.Line(line.offset(), text.replace(secret, REDACTED), false);
    }

    record QueryResult(byte[] body, int matches, int scannedBytes, String limitedBy) {
    }

    record OutputLine(String text, boolean matched, boolean truncated) {
    }

    private static final class Page {
        private final ObjectMapper json;
        private final boolean count;
        private final Map<Long, OutputLine> lines = new TreeMap<>();
        private int bytes;
        private int matches;
        private String limitedBy;

        Page(ObjectMapper json, boolean count) {
            this.json = json;
            this.count = count;
        }

        boolean add(LogLineScan.Line line, boolean matched) throws JsonProcessingException {
            if (count) return true;
            var existing = lines.get(line.offset());
            if (existing != null) {
                if (matched && !existing.matched())
                    lines.put(line.offset(), new OutputLine(line.text(), true, line.truncated()));
                return true;
            }
            var output = new OutputLine(line.text(), matched, line.truncated());
            int encoded = json.writeValueAsBytes(output).length + 1;
            if (bytes + encoded > MAX_RESPONSE_LINE_BYTES) {
                limitedBy = "RESPONSE_BYTES";
                return false;
            }
            lines.put(line.offset(), output);
            bytes += encoded;
            return true;
        }
    }
}
