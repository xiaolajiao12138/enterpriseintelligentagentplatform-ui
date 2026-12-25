package com.shenzhenenergy.newplatform.persistence.runtime;

import com.shenzhenenergy.newplatform.core.PersistenceConfiguration;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import com.shenzhenenergy.newplatform.persistence.shared.TransactionMapper;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

final class IntegrationLockProbe {
    public static void main(String[] arguments) throws Exception {
        var source = new DriverManagerDataSource(System.getenv("NEWPLATFORM_DB_URL"), System.getenv("POSTGRES_USER"), System.getenv("POSTGRES_PASSWORD"));
        var configuration = new PersistenceConfiguration();
        var sessions = new SqlSessionTemplate(configuration.sqlSessionFactory(source));
        var transactions = new TransactionTemplate(new DataSourceTransactionManager(source));
        transactions.setTimeout(15);
        var json = configuration.platformObjectMapper();
        var createOrder = new ArrayList<String>();
        long snapshotKey = ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest("asset-execution-snapshots".getBytes(StandardCharsets.UTF_8))).getLong();
        var transactionMapper = sessions.getMapper(TransactionMapper.class);
        var lockObserver = (TransactionMapper) Proxy.newProxyInstance(TransactionMapper.class.getClassLoader(), new Class<?>[]{TransactionMapper.class}, (proxy, method, values) -> {
            try {
                Object result = method.invoke(transactionMapper, values);
                if ("create-writer".equals(Thread.currentThread().getName()) && "lock".equals(method.getName()) && Long.valueOf(snapshotKey).equals(values[0])) createOrder.add("snapshot");
                return result;
            } catch (InvocationTargetException failure) {
                throw failure.getCause();
            }
        });
        var support = new PersistenceSupport(json, lockObserver, transactions);
        var constructor = AssetData.class.getConstructors()[0];
        var dependencies = new Object[constructor.getParameterCount()];
        for (int index = 0; index < dependencies.length; index++) {
            var type = constructor.getParameterTypes()[index];
            dependencies[index] = type == PersistenceSupport.class ? support : sessions.getMapper(type);
        }
        var assets = (AssetData) constructor.newInstance(dependencies);
        var mapper = sessions.getMapper(RuntimeMapper.class);
        var snapshotHeld = new CountDownLatch(1);
        var runRead = new CountDownLatch(1);
        var rowUpdated = new CountDownLatch(1);
        var allowMeterInsert = new CountDownLatch(1);
        String runId = arguments[0];
        var observed = (RuntimeMapper) Proxy.newProxyInstance(RuntimeMapper.class.getClassLoader(), new Class<?>[]{RuntimeMapper.class}, (proxy, method, values) -> {
            try {
                Object result = method.invoke(mapper, values);
                if ("create-writer".equals(Thread.currentThread().getName()) && "insertRun".equals(method.getName())) createOrder.add("insertRun");
                if ("run-writer".equals(Thread.currentThread().getName())) {
                    if ("findRun".equals(method.getName()) && runId.equals(values[0])) runRead.countDown();
                    if ("updateRun".equals(method.getName())) rowUpdated.countDown();
                }
                return result;
            } catch (InvocationTargetException failure) {
                throw failure.getCause();
            }
        });
        var records = new RuntimeData(observed, support, assets);
        var original = records.getRun(runId);
        @SuppressWarnings("unchecked")
        var model = (Map<String,Object>) ((Map<?,?>) original.data().get("resources")).get(original.resourceId());
        var jdbc = new JdbcTemplate(source);
        var before = jdbc.queryForMap("SELECT row_version,md5(result_data) AS receipt FROM runtime_run WHERE id=?", runId);
        String usageId = UUID.randomUUID().toString();
        var result = new LinkedHashMap<String,Object>();
        result.put("runId", runId);
        result.put("boundary", "Actual RuntimeData/AssetData/MyBatis/Spring REQUIRED transactions and PostgreSQL; controlled interleaving, no provider call; both transactions rollback");
        try (var workers = Executors.newFixedThreadPool(2)) {
            var meter = workers.submit(() -> transactions.execute(status -> support.locked("runtime:quota-accounting", () -> {
                String revision = assets.resolveSnapshot(original.resourceId(), model);
                snapshotHeld.countDown();
                await(allowMeterInsert, "meter insert release");
                var data = new LinkedHashMap<String,Object>();
                data.put("id", usageId);
                data.put("callId", usageId);
                data.put("runId", runId);
                data.put("modelRevisionId", revision);
                data.put("modelVersion", model.get("publishedVersion"));
                data.put("modelName", "DR04 transaction-only probe");
                data.put("model", "controlled-no-call");
                data.put("capability", "CHAT");
                data.put("status", "RESERVED");
                data.put("startedAt", Instant.now().toString());
                records.createUsage(usageId, original.ownerId(), original.resourceId(), data);
                status.setRollbackOnly();
                return null;
            })));
            await(snapshotHeld, "snapshot lock acquisition");
            var writer = workers.submit(() -> {
                Thread.currentThread().setName("run-writer");
                return transactions.execute(status -> {
                    records.saveRun(runId, original.ownerId(), original.resourceId(), original.data());
                    status.setRollbackOnly();
                    return null;
                });
            });
            await(runRead, "run writer entry");
            result.put("runUpdatedWhileSnapshotHeldByOtherTransaction", rowUpdated.await(2, TimeUnit.SECONDS));
            allowMeterInsert.countDown();
            for (var entry : Map.of("meter", meter, "writer", writer).entrySet()) {
                try {
                    entry.getValue().get(20, TimeUnit.SECONDS);
                    result.put(entry.getKey(), "PASS");
                } catch (Exception failure) {
                    Throwable cause = failure.getCause() == null ? failure : failure.getCause();
                    result.put(entry.getKey(), cause.getClass().getSimpleName() + ": " + cause.getMessage());
                }
            }
        } finally {
            allowMeterInsert.countDown();
        }
        result.put("runUnchangedAfterRollback", before.equals(jdbc.queryForMap("SELECT row_version,md5(result_data) AS receipt FROM runtime_run WHERE id=?", runId)));
        result.put("meterProbeRowsAfterRollback", jdbc.queryForObject("SELECT count(*) FROM meter_model_call WHERE id=?", Integer.class, usageId));
        String createId = UUID.randomUUID().toString();
        String originalName = Thread.currentThread().getName();
        Thread.currentThread().setName("create-writer");
        try {
            transactions.execute(status -> {
                var data = new LinkedHashMap<>(original.data());
                data.put("clientRequestId", UUID.randomUUID().toString());
                records.createRun(createId, original.ownerId(), original.resourceId(), data);
                status.setRollbackOnly();
                return null;
            });
        } finally {
            Thread.currentThread().setName(originalName);
        }
        result.put("createRunObservedOrder", createOrder);
        result.put("createdRunRowsAfterRollback", jdbc.queryForObject("SELECT count(*) FROM runtime_run WHERE id=?", Integer.class, createId));
        boolean passed = "PASS".equals(result.get("meter")) && "PASS".equals(result.get("writer"))
                && Boolean.FALSE.equals(result.get("runUpdatedWhileSnapshotHeldByOtherTransaction"))
                && Boolean.TRUE.equals(result.get("runUnchangedAfterRollback")) && Integer.valueOf(0).equals(result.get("meterProbeRowsAfterRollback"))
                && createOrder.equals(java.util.List.of("snapshot", "insertRun")) && Integer.valueOf(0).equals(result.get("createdRunRowsAfterRollback"));
        result.put("status", passed ? "PASS" : "FAIL");
        Files.writeString(Path.of(arguments[1]), json.writerWithDefaultPrettyPrinter().writeValueAsString(result) + "\n");
        System.out.println(json.writeValueAsString(result));
        if (!passed) System.exit(1);
    }

    private static void await(CountDownLatch signal, String description) {
        try {
            if (!signal.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Timed out: " + description);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(description, failure);
        }
    }
}
