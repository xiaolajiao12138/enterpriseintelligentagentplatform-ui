package com.shenzhenenergy.newplatform.migration;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import com.shenzhenenergy.newplatform.persistence.shared.LegacyImportHandler;
import com.shenzhenenergy.newplatform.persistence.shared.LegacyRecord;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** 停写窗口使用的离线迁移器：只读预检、按kind原子导入及独立只读核对。 */
public final class MigrationEngine {
    private final MigrationOptions options;
    private final LegacySourceMapper source;
    private final MigrationMapper ledger;
    private final ObjectMapper json;
    private final TransactionTemplate transactions;
    private final Map<String, LegacyImportHandler> handlers = new LinkedHashMap<>();
    private final Consumer<Map<String, Object>> progress;
    private final long lockKey;
    private final RetainedFixtures fixtures;
    private String activeKind = "", activeId = "";
    private Map<String, List<String>> primaryKeys;

    /** 注入只包含数据库持久化组件的离线上下文；不接收任何业务Service或外部存储客户端。 */
    public MigrationEngine(MigrationOptions options, LegacySourceMapper source, MigrationMapper ledger, ObjectMapper json,
            TransactionTemplate transactions, List<LegacyImportHandler> importers, Consumer<Map<String, Object>> progress) {
        this.options = options; this.source = source; this.ledger = ledger; this.json = json;
        this.transactions = transactions; this.progress = progress;
        this.fixtures = RetainedFixtures.load(options.retainedFixturesPath(), json);
        this.lockKey = ByteBuffer.wrap(digest((options.sourceSchema() + ":" + options.targetSchema()).getBytes(StandardCharsets.UTF_8))).getLong();
        for (LegacyImportHandler importer : importers) for (String kind : importer.kinds()) {
            if (!MigrationCatalog.KINDS.contains(kind)) throw new MigrationFailure("UNREGISTERED_HANDLER_KIND");
            if (handlers.putIfAbsent(kind, importer) != null) throw new MigrationFailure("DUPLICATE_IMPORT_HANDLER");
        }
        if (!handlers.keySet().equals(Set.copyOf(MigrationCatalog.KINDS))) throw new MigrationFailure("INCOMPLETE_IMPORT_HANDLERS");
    }

    /** 执行指定阶段并返回无正文JSON摘要；preflight与verify从不写账本或业务表。 */
    public Map<String, Object> run() {
        Baseline baseline = readOnly(() -> {
            MigrationRows.DatabaseIdentity identity = source.identity();
            String requestedDatabase = options.jdbcUrl().substring(options.jdbcUrl().lastIndexOf('/') + 1);
            if (!Set.of(90204, 90223).contains(identity.serverVersionNum) || !requestedDatabase.equals(identity.databaseName))
                throw new MigrationFailure("UNEXPECTED_DATABASE_IDENTITY");
            Inventory inventory = inventory();
            Set<String> existing = Set.copyOf(ledger.tables(options.targetSchema()));
            Set<String> missing = new LinkedHashSet<>(MigrationCatalog.TABLES);
            missing.add("migration_batch"); missing.add("migration_item"); missing.removeAll(existing);
            if (!missing.isEmpty()) return new Baseline(identity, inventory, null, null, missing);
            if (!options.targetSchema().equals(identity.currentSchema)) throw new MigrationFailure("UNEXPECTED_TARGET_SEARCH_PATH");
            preparePrimaryKeys();
            return new Baseline(identity, inventory, snapshot(), ledger.batch(options.sourceSchema(), options.targetSchema()), Set.of());
        });
        Map<String, Object> report = baseReport(baseline);
        if (!baseline.missingTables().isEmpty()) {
            report.put("targetReady", false); report.put("missingTargetTables", baseline.missingTables().stream().sorted().toList());
            report.put("ok", "preflight".equals(options.phase()));
            report.put("canImport", false);
            return report;
        }
        List<Map<String, String>> issues = baselineIssues(baseline);
        report.put("targetReady", true); report.put("targetHash", baseline.snapshot().hash());
        report.put("issues", issues); report.put("ok", issues.isEmpty()); report.put("canImport", issues.isEmpty());
        if (!issues.isEmpty() || "preflight".equals(options.phase())) return report;
        if ("verify".equals(options.phase())) return readOnly(() -> verify(baseline));

        MigrationRows.Batch batch = initializeBatch(baseline);
        try {
            List<String> ordered = allKinds();
            for (String kind : ordered) {
                activeKind = kind; activeId = "";
                boolean imported = importKind(kind, baseline.inventory(), batch.id);
                progress.accept(Map.of("event", "kind_committed", "sourceKind", kind, "skipped", !imported,
                        "sourceRecords", baseline.inventory().counts().get(kind).total));
            }
            // 最终以新只读快照重新扫描源，不能把最初预检水位当作停写一致性证据。
            Map<String, Object> verified = readOnly(() -> verify(baseline));
            transactions.executeWithoutResult(status -> {
                ledger.lock(lockKey);
                MigrationRows.Batch current = requiredBatch();
                ledger.checkpoint(current.id, current.targetHash, Boolean.TRUE.equals(verified.get("ok")) ? "IMPORTED" : "FAILED",
                        Boolean.TRUE.equals(verified.get("ok")) ? null : "FINAL_VERIFICATION_FAILED");
            });
            return verified;
        } catch (RuntimeException failure) {
            try { recordFailure(batch.id, failure); }
            catch (RuntimeException ledgerFailure) { failure.addSuppressed(ledgerFailure); }
            throw failure;
        }
    }

    /** 只输出源kind/id、异常类型和固定错误码，不透传驱动异常消息或业务payload。 */
    public Map<String, Object> failureReport(Throwable failure) {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("ok", false); report.put("phase", options.phase()); report.put("sourceKind", activeKind); report.put("sourceId", activeId);
        report.put("errorCode", safeCode(failure)); report.put("errorType", rootCause(failure).getClass().getName());
        String state = sqlState(failure); if (state != null) report.put("sqlState", state);
        // 只暴露数据库结构标识及代码位置，保留排错能力而不回显失败行、SQL参数或正文。
        Throwable root = rootCause(failure);
        report.put("failureOrigin", java.util.Arrays.stream(root.getStackTrace())
                .filter(frame -> frame.getClassName().startsWith("com.shenzhenenergy.newplatform."))
                .limit(6).map(StackTraceElement::toString).toList());
        if (root instanceof org.postgresql.util.PSQLException postgres && postgres.getServerErrorMessage() != null) {
            var detail = postgres.getServerErrorMessage();
            var object = new LinkedHashMap<String, String>();
            if (detail.getTable() != null) object.put("table", detail.getTable());
            if (detail.getColumn() != null) object.put("column", detail.getColumn());
            if (detail.getConstraint() != null) object.put("constraint", detail.getConstraint());
            report.put("databaseObject", object);
        }
        if (failure.getSuppressed().length > 0) report.put("failureLedgerError", safeCode(failure.getSuppressed()[0]));
        return report;
    }

    private MigrationRows.Batch initializeBatch(Baseline baseline) {
        return transactions.execute(status -> {
            ledger.lock(lockKey); lockTargets();
            MigrationRows.Batch current = ledger.batch(options.sourceSchema(), options.targetSchema());
            Snapshot actual = snapshot();
            if (current != null) {
                requireHash(current.retainedFixturesHash, fixtures.hash(), "FIXTURE_MANIFEST_CHANGED");
                requireHash(current.sourceHash, baseline.inventory().hash(), "SOURCE_CHANGED");
                requireHash(current.targetHash, actual.hash(), "TARGET_CHANGED");
                return current;
            }
            if (!actual.rows().isEmpty()) throw new MigrationFailure("UNTRACKED_TARGET_DATA");
            MigrationRows.Batch row = new MigrationRows.Batch(); row.id = UUID.randomUUID().toString();
            row.sourceInstance = "127.0.0.1:5432/" + baseline.identity().databaseName + " PostgreSQL " + baseline.identity().serverVersion;
            row.sourceSchema = options.sourceSchema(); row.targetSchema = options.targetSchema(); row.batchStatus = "IMPORTING";
            row.sourceHash = baseline.inventory().hash(); row.sourceCountsJson = encode(countsReport(baseline.inventory())); row.targetHash = actual.hash();
            row.retainedFixturesHash = fixtures.hash();
            ledger.insertBatch(row); return row;
        });
    }

    private boolean importKind(String kind, Inventory inventory, String batchId) {
        return Boolean.TRUE.equals(transactions.execute(status -> {
            ledger.lock(lockKey);
            MigrationRows.Batch current = requiredBatch();
            if (!batchId.equals(current.id)) throw new MigrationFailure("BATCH_CHANGED");
            requireHash(current.retainedFixturesHash, fixtures.hash(), "FIXTURE_MANIFEST_CHANGED");
            if (ledger.completedKinds(batchId).contains(kind)) return false;
            lockTargets();
            Snapshot before = snapshot(); requireHash(current.targetHash, before.hash(), "TARGET_CHANGED");
            requireHash(current.sourceHash, inventory.hash(), "SOURCE_CHANGED");
            List<MigrationRows.Item> items = new ArrayList<>();
            List<LegacyRecord> folders = new ArrayList<>();
            MessageDigest kindDigest = sha256();
            eachSource(kind, row -> {
                activeId = row.id;
                String hash = sourceHash(row);
                SourceStamp expected = inventory.records().get(sourceKey(kind, row.id));
                if (expected == null || expected.version() != row.version || !expected.hash().equals(hash)) throw new MigrationFailure("SOURCE_CHANGED");
                stamp(kindDigest, row.id); stamp(kindDigest, hash);
                RetainedFixtures.Entry fixture = fixtures.validate(row);
                boolean retained = fixture != null || MigrationCatalog.RETAINED.contains(kind);
                if (!retained) {
                    LegacyRecord record = legacy(row);
                    if ("file-folder".equals(kind)) folders.add(record);
                    else handlers.get(kind).importRecord(record);
                }
                MigrationRows.Item item = item(batchId, kind, row.id, "SOURCE", "source");
                item.sourceVersion = row.version; item.sourceHash = hash; item.sourceStatusCd = row.statusCd;
                item.result = fixture != null ? "RETAINED_FIXTURE" : retained ? "RETAINED" : "APPLIED";
                if (fixture != null) { item.retentionReason = fixture.reason(); item.provenance = fixture.provenance(); }
                if (retained) {
                    item.targetTable = options.sourceSchema() + ".platform_record"; item.targetId = row.id;
                    item.relationKey = encode(List.of(kind, row.id)); item.targetHash = hash;
                }
                items.add(item);
            });
            String actualKindHash = HexFormat.of().formatHex(kindDigest.digest());
            requireHash(inventory.kindHashes().get(kind), actualKindHash, "SOURCE_CHANGED");
            // 源摘要始终保持C排序；目录写入另按深度排序，让真实父目录先于子目录落库。
            // 仅暂存目录元数据，不改变源ID/版本，也不为缺失父目录构造替代记录。
            folders.sort(Comparator.comparingLong((LegacyRecord row) ->
                    Objects.toString(row.data().get("path"), "").chars().filter(c -> c == '/').count())
                    .thenComparing(LegacyRecord::id));
            for (LegacyRecord folder : folders) {
                activeId = folder.id(); handlers.get(kind).importRecord(folder);
            }
            // 资源/历史执行快照的循环引用必须在该离线事务内补齐，并计入同一次目标指纹。
            if (Set.of("resource-version", "runtime-run", "runtime-schedule", "runtime-schedule-trigger").contains(kind)) {
                LegacyImportHandler assets = handlers.get("resource");
                if (!(assets instanceof AssetData assetData)) throw new MigrationFailure("ASSET_RECONCILIATION_UNAVAILABLE");
                assetData.reconcileImportedReferences();
            }
            Snapshot after = snapshot();
            for (MigrationRows.Item item : items) {
                if ("APPLIED".equals(item.result)) locatePrimary(item, after);
                ledger.insertItem(item);
            }
            // 派生关系可能由多条源共同创建；按kind记差分，不假称某个关系只来自一条源。
            for (Map.Entry<TargetKey, String> row : after.rows().entrySet()) if (!Objects.equals(before.rows().get(row.getKey()), row.getValue())) {
                MigrationRows.Item mapping = item(batchId, kind, "", "KIND_TARGET", hashStrings(row.getKey().table(), row.getKey().key()));
                mapping.sourceHash = actualKindHash; mapping.targetTable = row.getKey().table(); mapping.relationKey = row.getKey().key();
                mapping.targetId = primaryId(row.getKey().key()); mapping.targetHash = row.getValue(); mapping.result = "APPLIED";
                ledger.insertItem(mapping);
            }
            if (!after.rows().keySet().containsAll(before.rows().keySet())) throw new MigrationFailure("IMPORT_REMOVED_TARGET_ROWS");
            MigrationRows.Item boundary = item(batchId, kind, "", "KIND", "kind");
            boundary.sourceHash = actualKindHash; boundary.result = "APPLIED"; ledger.insertItem(boundary);
            ledger.checkpoint(batchId, after.hash(), "IMPORTING", null);
            return true;
        }));
    }

    private void locatePrimary(MigrationRows.Item item, Snapshot snapshot) {
        String key = encode(List.of(item.sourceId));
        List<String> matches = MigrationCatalog.ANCHORS.get(item.sourceKind).stream()
                .filter(table -> snapshot.rows().containsKey(new TargetKey(table, key))).toList();
        if (matches.size() != 1) { activeId = item.sourceId; throw new MigrationFailure("TARGET_PRIMARY_MAPPING_MISSING_OR_AMBIGUOUS"); }
        item.targetTable = matches.getFirst(); item.targetId = item.sourceId; item.relationKey = key;
        item.targetHash = snapshot.rows().get(new TargetKey(item.targetTable, key));
    }

    private Map<String, Object> verify(Baseline initial) {
        Inventory actual = inventory(); Snapshot targets = snapshot();
        MigrationRows.Batch batch = ledger.batch(options.sourceSchema(), options.targetSchema());
        Map<String, Object> report = baseReport(new Baseline(initial.identity(), actual, targets, batch, Set.of()));
        List<Map<String, String>> issues = new ArrayList<>();
        if (batch == null) {
            issues.add(issue("MIGRATION_BATCH_MISSING", "", "")); report.put("ok", false); report.put("issues", issues); return report;
        }
        if (!batch.sourceHash.equals(actual.hash())) issues.add(issue("SOURCE_CHANGED", "", ""));
        if (!Objects.equals(batch.retainedFixturesHash, fixtures.hash())) issues.add(issue("FIXTURE_MANIFEST_CHANGED", "", ""));
        if (!batch.targetHash.equals(targets.hash())) issues.add(issue("TARGET_CHANGED", "", ""));
        Map<String, MigrationRows.Item> completed = new HashMap<>();
        for (MigrationRows.Item item : ledger.completedSources(batch.id)) {
            String key = sourceKey(item.sourceKind, item.sourceId);
            if (completed.put(key, item) != null) issues.add(issue("DUPLICATE_SOURCE_LEDGER", item.sourceKind, item.sourceId));
            SourceStamp stamp = actual.records().get(key);
            if (stamp == null || !Objects.equals(stamp.version(), item.sourceVersion) || !stamp.hash().equals(item.sourceHash)
                    || !stamp.statusCd().equals(item.sourceStatusCd)) issues.add(issue("SOURCE_RECORD_CHANGED", item.sourceKind, item.sourceId));
            RetainedFixtures.Entry fixture = fixtures.entry(item.sourceKind, item.sourceId);
            String expectedResult = fixture != null ? "RETAINED_FIXTURE" : MigrationCatalog.RETAINED.contains(item.sourceKind) ? "RETAINED" : "APPLIED";
            if (!expectedResult.equals(item.result)) issues.add(issue("SOURCE_DISPOSITION_CHANGED", item.sourceKind, item.sourceId));
            if (fixture != null && (!fixture.reason().equals(item.retentionReason) || !fixture.provenance().equals(item.provenance)))
                issues.add(issue("FIXTURE_PROVENANCE_CHANGED", item.sourceKind, item.sourceId));
            if ("APPLIED".equals(item.result) && !targets.rows().containsKey(new TargetKey(item.targetTable, item.relationKey)))
                issues.add(issue("TARGET_PRIMARY_MISSING", item.sourceKind, item.sourceId));
        }
        for (SourceStamp stamp : actual.records().values()) if (!completed.containsKey(sourceKey(stamp.kind(), stamp.id())))
            issues.add(issue("SOURCE_NOT_MAPPED", stamp.kind(), stamp.id()));
        for (MigrationRows.Item target : ledger.targetItems(batch.id)) if (!targets.rows().containsKey(new TargetKey(target.targetTable, target.relationKey)))
            issues.add(issue("DERIVED_TARGET_MISSING", target.sourceKind, ""));
        Set<String> completedKinds = Set.copyOf(ledger.completedKinds(batch.id));
        for (String kind : allKinds()) if (!completedKinds.contains(kind)) issues.add(issue("KIND_NOT_COMPLETED", kind, ""));
        List<Map<String, Object>> retained = new ArrayList<>();
        for (SourceStamp stamp : actual.records().values()) if (MigrationCatalog.RETAINED.contains(stamp.kind())) {
            Map<String, Object> record = new LinkedHashMap<>(); record.put("sourceKind", stamp.kind()); record.put("sourceId", stamp.id());
            record.put("sourceVersion", stamp.version()); record.put("sourceHash", stamp.hash()); record.put("statusCd", stamp.statusCd());
            record.put("retainedInSource", true); record.put("ledgerComplete", completed.containsKey(sourceKey(stamp.kind(), stamp.id()))); retained.add(record);
        }
        report.put("batchId", batch.id); report.put("targetHash", targets.hash()); report.put("mappedSourceRecords", completed.size());
        report.put("appliedSourceRecords", completed.values().stream().filter(item -> "APPLIED".equals(item.result)).count());
        report.put("retainedFixtureLedgerCount", completed.values().stream().filter(item -> "RETAINED_FIXTURE".equals(item.result)).count());
        report.put("retainedFixtures", fixtureReport(actual, completed));
        report.put("retainedRecords", retained); report.put("targetRowsByTable", targets.counts()); report.put("completedKinds", completedKinds.stream().sorted().toList());
        report.put("issues", issues); report.put("ok", issues.isEmpty());
        report.put("fieldSemanticsVerified", false);
        report.put("verificationScope", "源分类/墓碑计数、逐源映射、六类命名空间及精确合成证据清单留存、源版本摘要及目标主键/摘要；业务字段语义由独立对账补充");
        return report;
    }

    private List<Map<String, String>> baselineIssues(Baseline baseline) {
        List<Map<String, String>> issues = new ArrayList<>();
        if (baseline.batch() == null) {
            if (!baseline.snapshot().rows().isEmpty()) issues.add(issue("UNTRACKED_TARGET_DATA", "", ""));
        } else {
            if (!Objects.equals(baseline.batch().retainedFixturesHash, fixtures.hash())) issues.add(issue("FIXTURE_MANIFEST_CHANGED", "", ""));
            if (!baseline.batch().sourceHash.equals(baseline.inventory().hash())) issues.add(issue("SOURCE_CHANGED", "", ""));
            if (!baseline.batch().targetHash.equals(baseline.snapshot().hash())) issues.add(issue("TARGET_CHANGED", "", ""));
        }
        return issues;
    }

    private Inventory inventory() {
        List<String> actualKinds = source.kinds(options.sourceSchema());
        Set<String> known = new LinkedHashSet<>(allKinds());
        for (String kind : actualKinds) if (!known.contains(kind)) { activeKind = kind; activeId = ""; throw new MigrationFailure("UNKNOWN_SOURCE_KIND"); }
        Map<String, Count> counts = new LinkedHashMap<>(); Map<String, SourceStamp> records = new LinkedHashMap<>();
        Map<String, String> hashes = new LinkedHashMap<>(); MessageDigest total = sha256();
        for (String kind : allKinds()) {
            activeKind = kind; activeId = "";
            Count count = new Count(); counts.put(kind, count); MessageDigest kindHash = sha256();
            eachSource(kind, row -> {
                activeId = row.id; validateSource(row);
                RetainedFixtures.Entry fixture = fixtures.validate(row);
                // 精确保留的合成证据不需要构造业务聚合，其余源仍执行原有对象结构预检。
                if (fixture == null) legacy(row);
                String hash = sourceHash(row);
                count.total++; if ("VALID".equals(row.statusCd)) count.valid++; else count.deleted++;
                records.put(sourceKey(kind, row.id), new SourceStamp(kind, row.id, row.version, row.statusCd, hash));
                stamp(kindHash, row.id); stamp(kindHash, hash);
            });
            String hash = HexFormat.of().formatHex(kindHash.digest()); hashes.put(kind, hash); stamp(total, kind); stamp(total, hash);
        }
        for (RetainedFixtures.Entry entry : fixtures.entries().values()) if (!records.containsKey(sourceKey(entry.kind(), entry.id()))) {
            activeKind = entry.kind(); activeId = entry.id(); throw new MigrationFailure("FIXTURE_SOURCE_NOT_FOUND");
        }
        activeKind = ""; activeId = "";
        return new Inventory(counts, records, hashes, HexFormat.of().formatHex(total.digest()));
    }

    private void eachSource(String kind, Consumer<MigrationRows.Source> consumer) {
        String cursor = null;
        while (true) {
            List<MigrationRows.Source> page = source.page(options.sourceSchema(), kind, cursor, options.pageSize());
            if (page.isEmpty()) return;
            for (MigrationRows.Source row : page) consumer.accept(row);
            String next = page.getLast().id;
            if (Objects.equals(cursor, next)) throw new MigrationFailure("SOURCE_CURSOR_STALLED");
            cursor = next;
        }
    }

    private void validateSource(MigrationRows.Source row) {
        if (row.id == null || row.id.isEmpty() || row.version < 1 || row.createdAt == null || row.updatedAt == null
                || !("VALID".equals(row.statusCd) || "DELETED".equals(row.statusCd))) throw new MigrationFailure("INVALID_SOURCE_METADATA");
    }

    private LegacyRecord legacy(MigrationRows.Source row) {
        try {
            Map<String, Object> data = json.readValue(row.payload, new TypeReference<LinkedHashMap<String, Object>>() {});
            if (data == null) throw new MigrationFailure("INVALID_SOURCE_OBJECT");
            return new LegacyRecord(row.kind, row.id, row.ownerId, row.resourceId, data, row.version, row.statusCd,
                    row.createdAt.toInstant(), row.updatedAt.toInstant());
        } catch (MigrationFailure failure) { throw failure; }
        catch (Exception failure) { throw new MigrationFailure("INVALID_SOURCE_OBJECT"); }
    }

    private void preparePrimaryKeys() {
        Map<String, List<MigrationRows.PrimaryKey>> grouped = new HashMap<>();
        for (MigrationRows.PrimaryKey key : ledger.primaryKeys(options.targetSchema())) if (MigrationCatalog.TABLES.contains(key.tableName)) {
            MigrationOptions.identifier(key.columnName); grouped.computeIfAbsent(key.tableName, ignored -> new ArrayList<>()).add(key);
        }
        Map<String, List<String>> result = new TreeMap<>();
        for (String table : MigrationCatalog.TABLES) {
            List<MigrationRows.PrimaryKey> keys = grouped.get(table);
            if (keys == null || keys.isEmpty()) throw new MigrationFailure("TARGET_PRIMARY_KEY_MISSING");
            result.put(table, keys.stream().sorted(Comparator.comparingInt(key -> key.ordinal)).map(key -> key.columnName).toList());
        }
        primaryKeys = result;
    }

    private Snapshot snapshot() {
        Map<TargetKey, String> rows = new LinkedHashMap<>(); Map<String, Long> counts = new LinkedHashMap<>(); MessageDigest total = sha256();
        for (Map.Entry<String, List<String>> entry : primaryKeys.entrySet()) {
            String table = entry.getKey();
            String expression = "CAST(array_to_json(ARRAY[" + entry.getValue().stream().map(column -> "CAST(t.\"" + column + "\" AS TEXT)")
                    .collect(Collectors.joining(",")) + "]) AS TEXT)";
            List<MigrationRows.Fingerprint> fingerprints = ledger.fingerprints(options.targetSchema(), table, expression);
            counts.put(table, (long) fingerprints.size()); stamp(total, table);
            for (MigrationRows.Fingerprint fingerprint : fingerprints) {
                // 规范化主键JSON数组；PostgreSQL与Jackson对空白的输出差异不影响定位。
                String key = canonicalKey(fingerprint.targetKey);
                if (rows.put(new TargetKey(table, key), fingerprint.targetHash) != null) throw new MigrationFailure("DUPLICATE_TARGET_PRIMARY_KEY");
                stamp(total, key); stamp(total, fingerprint.targetHash);
            }
        }
        return new Snapshot(rows, counts, HexFormat.of().formatHex(total.digest()));
    }

    private String canonicalKey(String key) {
        try { return encode(json.readValue(key, new TypeReference<List<String>>() {})); }
        catch (Exception failure) { throw new MigrationFailure("INVALID_TARGET_PRIMARY_KEY"); }
    }

    private String primaryId(String key) {
        try { List<String> parts = json.readValue(key, new TypeReference<List<String>>() {}); return parts.size() == 1 ? parts.getFirst() : null; }
        catch (Exception failure) { throw new MigrationFailure("INVALID_TARGET_PRIMARY_KEY"); }
    }

    private void lockTargets() {
        String tables = MigrationCatalog.TABLES.stream().sorted().map(table -> "\"" + options.targetSchema() + "\".\"" + table + "\"")
                .collect(Collectors.joining(","));
        ledger.lockTargets(tables);
    }

    private void recordFailure(String batchId, Throwable failure) {
        // 失败kind已整体回滚，错误记录另开短事务，历史成功水位保持不变。
        transactions.executeWithoutResult(status -> {
            ledger.lock(lockKey); MigrationRows.Batch current = requiredBatch();
            MigrationRows.Item item = item(batchId, activeKind, activeId, "FAILURE", UUID.randomUUID().toString());
            item.result = "FAILED"; item.errorCode = safeCode(failure); item.errorType = rootCause(failure).getClass().getName(); item.sqlState = sqlState(failure);
            ledger.insertItem(item); ledger.checkpoint(batchId, current.targetHash, "FAILED", item.errorCode);
        });
    }

    private MigrationRows.Batch requiredBatch() {
        MigrationRows.Batch batch = ledger.batch(options.sourceSchema(), options.targetSchema());
        if (batch == null) throw new MigrationFailure("MIGRATION_BATCH_MISSING");
        return batch;
    }

    private Map<String, Object> baseReport(Baseline baseline) {
        Map<String, Object> report = new LinkedHashMap<>(); report.put("phase", options.phase()); report.put("sourceEndpoint", "127.0.0.1:5432");
        report.put("database", baseline.identity().databaseName); report.put("serverVersion", baseline.identity().serverVersion);
        report.put("serverVersionNum", baseline.identity().serverVersionNum);
        report.put("sourceSchema", options.sourceSchema()); report.put("targetSchema", options.targetSchema()); report.put("sourceHash", baseline.inventory().hash());
        report.put("sourceCounts", countsReport(baseline.inventory())); report.put("sourceRecords", baseline.inventory().records().size());
        report.put("productionKinds", MigrationCatalog.KINDS); report.put("retainedKinds", MigrationCatalog.RETAINED); report.put("transactionScope", "kind");
        report.put("retainedFixturesHash", fixtures.hash()); report.put("retainedFixtureCount", fixtures.entries().size());
        report.put("retainedFixtures", fixtureReport(baseline.inventory(), null));
        Map<String, Long> byKind = new TreeMap<>();
        fixtures.entries().values().forEach(entry -> byKind.merge(entry.kind(), 1L, Long::sum));
        report.put("retainedFixtureCountsByKind", byKind);
        return report;
    }

    private List<Map<String, Object>> fixtureReport(Inventory inventory, Map<String, MigrationRows.Item> completed) {
        List<Map<String, Object>> report = new ArrayList<>();
        fixtures.entries().values().stream().sorted(Comparator.comparing(RetainedFixtures.Entry::kind).thenComparing(RetainedFixtures.Entry::id)).forEach(entry -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("sourceKind", entry.kind()); item.put("sourceId", entry.id()); item.put("sourceVersion", entry.sourceVersion());
            item.put("statusCd", entry.statusCd()); item.put("payloadSha256", entry.payloadSha256());
            SourceStamp stamp = inventory.records().get(sourceKey(entry.kind(), entry.id()));
            item.put("sourcePresent", stamp != null); if (stamp != null) item.put("sourceHash", stamp.hash());
            item.put("result", "RETAINED_FIXTURE"); item.put("reason", entry.reason()); item.put("provenance", entry.provenance());
            if (completed != null) {
                MigrationRows.Item ledgerItem = completed.get(sourceKey(entry.kind(), entry.id()));
                item.put("ledgerComplete", ledgerItem != null && "RETAINED_FIXTURE".equals(ledgerItem.result));
            }
            report.add(item);
        });
        return report;
    }

    private Map<String, Object> countsReport(Inventory inventory) {
        Map<String, Object> result = new LinkedHashMap<>();
        inventory.counts().forEach((kind, count) -> result.put(kind, Map.of("total", count.total, "valid", count.valid, "deleted", count.deleted)));
        return result;
    }

    private <T> T readOnly(Supplier<T> work) {
        TransactionTemplate read = new TransactionTemplate(Objects.requireNonNull(transactions.getTransactionManager()));
        read.setReadOnly(true); read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        return read.execute(status -> work.get());
    }

    private String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (Exception failure) { throw new MigrationFailure("MIGRATION_JSON_FAILED"); }
    }

    private static MigrationRows.Item item(String batchId, String kind, String id, String scope, String key) {
        MigrationRows.Item item = new MigrationRows.Item(); item.batchId = batchId; item.sourceKind = kind; item.sourceId = id;
        item.mappingScope = scope; item.mappingKey = key; return item;
    }

    private static String sourceHash(MigrationRows.Source row) {
        return hashStrings(row.kind, row.id, row.ownerId, row.resourceId, row.payload, Long.toString(row.version), row.statusCd,
                row.createdAt.toInstant().toString(), row.updatedAt.toInstant().toString());
    }

    private static List<String> allKinds() {
        List<String> result = new ArrayList<>(MigrationCatalog.KINDS); result.addAll(MigrationCatalog.RETAINED); return result;
    }

    private static String sourceKey(String kind, String id) { return kind + '\u0000' + id; }
    private static Map<String, String> issue(String code, String kind, String id) { return Map.of("errorCode", code, "sourceKind", kind, "sourceId", id); }
    private static void requireHash(String expected, String actual, String code) { if (!Objects.equals(expected, actual)) throw new MigrationFailure(code); }
    private static byte[] digest(byte[] value) { return sha256().digest(value); }
    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (Exception failure) { throw new MigrationFailure("SHA256_UNAVAILABLE"); }
    }
    private static String hashStrings(String... fields) {
        MessageDigest hash = sha256(); for (String field : fields) stamp(hash, field); return HexFormat.of().formatHex(hash.digest());
    }
    private static void stamp(MessageDigest hash, String value) {
        byte[] bytes = value == null ? null : value.getBytes(StandardCharsets.UTF_8);
        hash.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes == null ? -1 : bytes.length).array()); if (bytes != null) hash.update(bytes);
    }
    private static Throwable rootCause(Throwable failure) {
        Set<Throwable> visited = new LinkedHashSet<>(); Throwable root = failure;
        while (root.getCause() != null && visited.add(root) && !visited.contains(root.getCause())) root = root.getCause(); return root;
    }
    private static String safeCode(Throwable failure) {
        Set<Throwable> visited = new LinkedHashSet<>();
        for (Throwable current = failure; current != null && visited.add(current); current = current.getCause()) {
            if (current instanceof MigrationFailure migration) return migration.code();
            if (current instanceof ApiException api && api.code() != null && api.code().matches("[A-Z][A-Z0-9_]{0,79}")) return api.code();
        }
        return "MIGRATION_EXECUTION_FAILED";
    }
    private static String sqlState(Throwable failure) {
        Set<Throwable> visited = new LinkedHashSet<>();
        for (Throwable current = failure; current != null && visited.add(current); current = current.getCause())
            if (current instanceof SQLException sql && sql.getSQLState() != null && sql.getSQLState().matches("[A-Z0-9]{5}")) return sql.getSQLState();
        return null;
    }

    private record TargetKey(String table, String key) {}
    private record Snapshot(Map<TargetKey, String> rows, Map<String, Long> counts, String hash) {}
    private record SourceStamp(String kind, String id, long version, String statusCd, String hash) {}
    private record Inventory(Map<String, Count> counts, Map<String, SourceStamp> records, Map<String, String> kindHashes, String hash) {}
    private record Baseline(MigrationRows.DatabaseIdentity identity, Inventory inventory, Snapshot snapshot, MigrationRows.Batch batch, Set<String> missingTables) {}
    private static final class Count { long total, valid, deleted; }
}
