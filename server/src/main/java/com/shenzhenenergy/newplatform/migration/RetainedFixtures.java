package com.shenzhenenergy.newplatform.migration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** 维护者明确批准的历史合成证据清单，精确逐行匹配，不按名称或前缀推断。 */
final class RetainedFixtures {
    private final String hash;
    private final Map<String, Entry> entries;

    private RetainedFixtures(String hash, Map<String, Entry> entries) { this.hash = hash; this.entries = Map.copyOf(entries); }

    /** 固定读取一次清单字节，后续批次检查使用实际参与本轮迁移的文件摘要。 */
    static RetainedFixtures load(String filename, ObjectMapper json) {
        if (filename == null) return new RetainedFixtures(payloadHash(""), Map.of());
        try {
            byte[] bytes = Files.readAllBytes(Path.of(filename));
            JsonNode root = json.readTree(bytes);
            if (root == null || !root.isObject() || !root.path("formatVersion").isIntegralNumber()
                    || !root.path("formatVersion").canConvertToLong() || root.path("formatVersion").asLong() != 1 || !root.path("entries").isArray())
                throw new MigrationFailure("INVALID_FIXTURE_MANIFEST");
            Map<String, Entry> entries = new LinkedHashMap<>();
            for (JsonNode node : root.path("entries")) {
                if (!node.isObject()) throw new MigrationFailure("INVALID_FIXTURE_ENTRY");
                String kind = text(node, "kind"), id = text(node, "id");
                if (!MigrationCatalog.KINDS.contains(kind) && !MigrationCatalog.RETAINED.contains(kind))
                    throw new MigrationFailure("FIXTURE_UNKNOWN_KIND");
                // 正式审计事件与链头只能无损迁移，清单不能改变正式摘要链的组成。
                if (Set.of("runtime-audit", "operations-audit-head").contains(kind))
                    throw new MigrationFailure("FIXTURE_AUDIT_CHAIN_FORBIDDEN");
                JsonNode version = node.path("sourceVersion");
                String status = text(node, "statusCd"), payloadHash = text(node, "payloadSha256");
                if (id.length() > 240 || !version.isIntegralNumber() || !version.canConvertToLong() || version.asLong() < 1
                        || !Set.of("VALID", "DELETED").contains(status) || !payloadHash.matches("[a-f0-9]{64}"))
                    throw new MigrationFailure("INVALID_FIXTURE_ENTRY");
                Entry entry = new Entry(kind, id, version.asLong(), status, payloadHash, text(node, "reason"), text(node, "provenance"));
                if (entries.putIfAbsent(key(kind, id), entry) != null) throw new MigrationFailure("DUPLICATE_FIXTURE_ENTRY");
            }
            return new RetainedFixtures(sha256(bytes), entries);
        } catch (MigrationFailure failure) { throw failure; }
        catch (Exception failure) { throw new MigrationFailure("FIXTURE_MANIFEST_UNREADABLE"); }
    }

    /** 匹配到的每条源记录都必须保持版本、墓碑和原始payload字节摘要不变。 */
    Entry validate(MigrationRows.Source row) {
        Entry entry = entry(row.kind, row.id);
        if (entry == null) return null;
        if (entry.sourceVersion() != row.version) throw new MigrationFailure("FIXTURE_SOURCE_VERSION_CHANGED");
        if (!entry.statusCd().equals(row.statusCd)) throw new MigrationFailure("FIXTURE_SOURCE_STATUS_CHANGED");
        if (!entry.payloadSha256().equals(payloadHash(row.payload))) throw new MigrationFailure("FIXTURE_SOURCE_PAYLOAD_CHANGED");
        return entry;
    }

    Entry entry(String kind, String id) { return entries.get(key(kind, id)); }
    String hash() { return hash; }
    Map<String, Entry> entries() { return entries; }

    /** 与原始payloadSha256约定一致：直接计算TEXT的UTF-8摘要，不重新序列化JSON。 */
    private static String payloadHash(String value) { return sha256(value.getBytes(StandardCharsets.UTF_8)); }
    private static String sha256(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (Exception failure) { throw new MigrationFailure("SHA256_UNAVAILABLE"); }
    }
    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isTextual() || value.asText().isBlank()) throw new MigrationFailure("INVALID_FIXTURE_ENTRY");
        return value.asText();
    }
    private static String key(String kind, String id) { return kind + '\u0000' + id; }

    /** 只保存维护者提供的来源身份、摘要与证据位置，不保存源正文。 */
    record Entry(String kind, String id, long sourceVersion, String statusCd, String payloadSha256, String reason, String provenance) {}
}
