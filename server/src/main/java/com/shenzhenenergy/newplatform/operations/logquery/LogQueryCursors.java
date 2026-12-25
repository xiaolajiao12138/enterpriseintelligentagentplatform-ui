package com.shenzhenenergy.newplatform.operations.logquery;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.ApiException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/**
 * 游标保存快照长度、已处理位置和筛选摘要，返回的值不携带文件路径或筛选原文。
 */
final class LogQueryCursors {
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();
    private final SecretKeySpec signatureKey;
    private final ObjectMapper json;
    private final String instance = UUID.randomUUID().toString();

    LogQueryCursors(String secret, ObjectMapper json) {
        this.signatureKey = new SecretKeySpec(digest("newplatform-log-query-cursor\n" + secret), "HmacSHA256");
        this.json = json;
    }

    static ApiException stale() {
        return new ApiException(409, "LOG_CURSOR_STALE", "日志文件已更新或游标已过期，请重新查询");
    }

    static byte[] digest(String text) {
        return digest(text.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] digest(byte[] value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value);
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException(error);
        }
    }

    String instance() {
        return instance;
    }

    String fingerprint(LogQuery query) throws JsonProcessingException {
        byte[] criteria = json.writeValueAsBytes(List.of(query.startLine(), query.endLine(), query.filters()));
        return HexFormat.of().formatHex(digest(criteria));
    }

    String issue(String generation, LogQuery.Mode mode, String fingerprint, long snapshotSize, Position pos, int pendingContext) {
        String payload = String.join("\n", instance, generation, mode.name(), fingerprint,
                Long.toString(snapshotSize), Long.toString(pos.offset()), Long.toString(pos.line()), pos.phase().name(),
                Integer.toString(pendingContext), Long.toString(Instant.now().getEpochSecond() + 600));
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        return ENCODER.encodeToString(bytes) + "." + ENCODER.encodeToString(sign(bytes));
    }

    Cursor read(LogQuery query, String generation, long fileSize, String fingerprint) {
        String[] parts = query.cursor().split("\\.", -1);
        if (parts.length != 2) throw LogQuery.invalid();
        try {
            byte[] bytes = DECODER.decode(parts[0]);
            if (!MessageDigest.isEqual(sign(bytes), DECODER.decode(parts[1]))) throw LogQuery.invalid();
            String[] fields = new String(bytes, StandardCharsets.UTF_8).split("\n", -1);
            if (fields.length != 10) throw LogQuery.invalid();
            long snapshot = Long.parseLong(fields[4]);
            if (!instance.equals(fields[0]) || !generation.equals(fields[1]) || fileSize < snapshot
                    || Instant.now().getEpochSecond() >= Long.parseLong(fields[9])) throw stale();
            if (!query.mode().name().equals(fields[2]) || !fingerprint.equals(fields[3])) throw LogQuery.invalid();
            return new Cursor(snapshot, new Position(Long.parseLong(fields[5]), Long.parseLong(fields[6]), Phase.valueOf(fields[7])),
                    Integer.parseInt(fields[8]));
        } catch (IllegalArgumentException error) {
            throw LogQuery.invalid();
        }
    }

    private byte[] sign(byte[] bytes) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(signatureKey);
            return mac.doFinal(bytes);
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException(error);
        }
    }

    enum Phase {LINE_START, LONG_LINE, TAIL_END}

    record Position(long offset, long line, Phase phase) {
    }

    record Cursor(long snapshotSize, Position position, int pendingContext) {
    }
}
