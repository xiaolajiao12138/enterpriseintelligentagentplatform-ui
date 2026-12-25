package com.shenzhenenergy.newplatform.knowledge;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeData;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeMapper;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.JobRow;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import com.shenzhenenergy.newplatform.persistence.shared.TransactionMapper;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Proxy;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** 真实任务持久化投影的往返检查；Mapper和事务只使用内存替身。 */
public final class DoclingPersistenceProbe {
    public static void main(String[] args) {
        Map<String, JobRow> rows = new LinkedHashMap<>();
        var mapper = (KnowledgeMapper) Proxy.newProxyInstance(KnowledgeMapper.class.getClassLoader(),
                new Class<?>[]{KnowledgeMapper.class}, (proxy, method, values) -> switch (method.getName()) {
                    case "findJob" -> rows.get(values[0]);
                    case "insertJob", "updateJob" -> { var row = (JobRow) values[0]; rows.put(row.id, row); yield 1; }
                    default -> throw new AssertionError("未预期的Mapper调用: " + method.getName());
                });
        var transactions = new TransactionTemplate() {
            @Override public <T> T execute(TransactionCallback<T> callback) {
                return callback.doInTransaction(new SimpleTransactionStatus());
            }
        };
        var locks = new TransactionMapper() {
            public void lock(long key) { }
            public String currentSchema() { return "docling_fixture"; }
        };
        var data = new KnowledgeData(mapper, new PersistenceSupport(new ObjectMapper(), locks, transactions), null);
        Map<String, Object> parser = Map.of("engine", "DOCLING", "taskId", "fixture-task",
                "endpoint", "http://127.0.0.1:1/gateway", "state", "started",
                "options", Map.of("do_ocr", true, "to_formats", java.util.List.of("md", "json")));
        Map<String, Object> job = new LinkedHashMap<>(Map.of("kind", "INDEX", "status", "RUNNING",
                "stage", "DOCLING_POLL", "details", Map.of("parser", parser)));
        data.createJob("fixture-job", "fixture-user", "", job);
        equal(parser, Values.object(Values.object(data.getJob("fixture-job").data(), "details"), "parser"),
                "Docling任务标识和解析参数必须往返保存");
        job = new LinkedHashMap<>(data.getJob("fixture-job").data());
        job.put("stage", "FAILED"); job.put("status", "INTERRUPTED");
        data.saveJob("fixture-job", "fixture-user", "", job);
        equal(parser, Values.object(Values.object(data.getJob("fixture-job").data(), "details"), "parser"),
                "阶段或中断更新不能丢失原Docling任务");
        equal("INTERRUPTED", data.getJob("fixture-job").data().get("status"), "任务状态仍按原类型列保存");
        System.out.println("DOCLING_PERSISTENCE_PASSED checks=3");
    }

    private static void equal(Object expected, Object actual, String message) {
        if (!Objects.equals(expected, actual)) throw new AssertionError(message + " expected=" + expected + " actual=" + actual);
    }
}
