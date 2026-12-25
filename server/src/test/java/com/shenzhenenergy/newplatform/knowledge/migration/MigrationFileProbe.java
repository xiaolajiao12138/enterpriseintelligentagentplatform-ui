package com.shenzhenenergy.newplatform.knowledge.migration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.knowledge.FileService;
import com.shenzhenenergy.newplatform.knowledge.KnowledgeTypes;
import com.shenzhenenergy.newplatform.knowledge.storage.FileStorageService;
import com.shenzhenenergy.newplatform.persistence.files.FileData;
import com.shenzhenenergy.newplatform.persistence.files.FileMapper;
import com.shenzhenenergy.newplatform.persistence.files.FileRow;
import com.shenzhenenergy.newplatform.persistence.files.FileWriteJobRow;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import com.shenzhenenergy.newplatform.persistence.shared.TransactionMapper;
import com.shenzhenenergy.newplatform.persistence.storage.ContentData;
import com.shenzhenenergy.newplatform.persistence.storage.ContentMapper;
import com.shenzhenenergy.newplatform.persistence.storage.ContentRow;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

/**
 * 真实文件服务、文件编解码、数据库正文存储的内存Mapper探针；临时读副本由存储自动释放。
 */
public final class MigrationFileProbe {
    private static int checks;

    public static void main(String[] args) throws Exception {
        var locks = (TransactionMapper) Proxy.newProxyInstance(TransactionMapper.class.getClassLoader(), new Class<?>[]{TransactionMapper.class}, (p, m, a) -> null);
        var transactions = new AbstractPlatformTransactionManager() {
            @Override
            protected Object doGetTransaction() {
                return new Object();
            }

            @Override
            protected void doBegin(Object transaction, TransactionDefinition definition) {
            }

            @Override
            protected void doCommit(DefaultTransactionStatus status) {
            }

            @Override
            protected void doRollback(DefaultTransactionStatus status) {
            }
        };
        var support = new PersistenceSupport(new ObjectMapper(), locks, new TransactionTemplate(transactions));
        var memory = new Memory();
        var fileMapper = (FileMapper) Proxy.newProxyInstance(FileMapper.class.getClassLoader(), new Class<?>[]{FileMapper.class}, (p, m, a) -> switch (m.getName()) {
            case "findFile" -> memory.files.get(a[0]);
            case "insertFile" -> {
                if (memory.failMetadata) {
                    memory.failMetadata = false;
                    throw new ApiException(500, "SIMULATED_METADATA_FAILURE", "合成元数据中断");
                }
                FileRow row = (FileRow) a[0];
                memory.files.put(row.id, row);
                yield 1;
            }
            case "findFileWriteJob" -> memory.jobs.get(a[0]);
            case "insertFileWriteJob", "updateFileWriteJob" -> {
                FileWriteJobRow row = (FileWriteJobRow) a[0];
                memory.jobs.put(row.id, row);
                yield 1;
            }
            case "listUnfinishedFileWriteJobs" ->
                    memory.jobs.values().stream().filter(row -> !"SUCCEEDED".equals(row.jobStatus)).toList();
            default -> throw new UnsupportedOperationException(m.getName());
        });
        var data = new FileData(fileMapper, support);
        var storage = new FileStorageService(new ContentData(memory, support), null, ".", "database", "", "", "", "", true, "", "");
        var files = new FileService(data, support, null, ".", 100000, storage, null, null) {
            @Override
            public Map<String, Object> publicEntry(KnowledgeTypes.FileEntry file) {
                return Map.of("id", file.id(), "sha256", file.sha256());
            }
        };
        var actor = new Actor("owner", "迁移", List.of(), List.of());
        byte[] bytes = "真实正文".getBytes(StandardCharsets.UTF_8);
        var first = files.persistMigration(actor, "same-id", "/source/会议.txt", bytes);
        equal(first, files.persistMigration(actor, "same-id", "renamed.txt", bytes), "重复写复用同一文件");
        equal(1, memory.writes, "同内容只写一次正文");
        equal("会议.txt", files.entry("same-id").name(), "首次元数据冻结原文件名");
        equal("MIGRATION", files.entry("same-id").category(), "业务原件不作为普通上传");
        fails("CONTENT_CONFLICT", () -> files.persistMigration(actor, "same-id", "other.txt", new byte[]{1}));
        memory.failMetadata = true;
        fails("SIMULATED_METADATA_FAILURE", () -> files.persistMigration(actor, "crash-id", "中断.txt", bytes));
        equal(2, memory.writes, "中断前真实正文已保存");
        equal("FAILED", memory.jobs.get("crash-id").jobStatus, "失败持久可查");
        files.recoverWrites();
        equal("SUCCEEDED", memory.jobs.get("crash-id").jobStatus, "启动恢复补全元数据");
        equal("crash-id", files.entry("crash-id").id(), "恢复保留预留ID");
        files.persistMigration(actor, "crash-id", "new-name.txt", bytes);
        equal(2, memory.writes, "上传后中断恢复不再写原件");
        memory.content.remove("file:same-id");
        files.persistMigration(actor, "same-id", "会议.txt", bytes);
        equal(3, memory.writes, "确实缺原件时沿用固定ID补写");
        try (var executor = Executors.newFixedThreadPool(2)) {
            var a = executor.submit(() -> files.persistMigration(actor, "parallel-id", "并发.txt", bytes));
            var b = executor.submit(() -> files.persistMigration(actor, "parallel-id", "并发.txt", bytes));
            equal(a.get(), b.get(), "并发相同ID返回相同原件");
        }
        equal(4, memory.writes, "并发相同内容只写一次");
        equal(3, memory.files.size(), "重跑恢复并发均不增重复文件行");
        System.out.println("MIGRATION_FILE_PASSED checks=" + checks);
    }

    private static void equal(Object expected, Object actual, String label) {
        checks++;
        if (!Objects.equals(expected, actual))
            throw new AssertionError(label + " expected=" + expected + " actual=" + actual);
    }

    private static void fails(String code, Runnable work) {
        try {
            work.run();
            throw new AssertionError("应失败 " + code);
        } catch (ApiException error) {
            equal(code, error.code(), "错误码");
        }
    }

    private static final class Memory implements ContentMapper {
        final Map<String, ContentRow> content = new ConcurrentHashMap<>();
        final Map<String, FileRow> files = new ConcurrentHashMap<>();
        final Map<String, FileWriteJobRow> jobs = new ConcurrentHashMap<>();
        boolean failMetadata;
        int writes;

        @Override
        public ContentRow findContent(String category, String key) {
            return content.get(category + ":" + key);
        }

        @Override
        public int insertContent(ContentRow row) {
            content.put(row.category + ":" + row.contentKey, row);
            writes++;
            return 1;
        }

        @Override
        public String findCredential(String name) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<String> credentialNames() {
            throw new UnsupportedOperationException();
        }

        @Override
        public int insertCredential(String name, String value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int updateCredential(String name, String value) {
            throw new UnsupportedOperationException();
        }
    }
}
