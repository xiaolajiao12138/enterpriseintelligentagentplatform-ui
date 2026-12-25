package com.shenzhenenergy.newplatform.knowledge.migration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.SecretService;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.knowledge.FileService;
import com.shenzhenenergy.newplatform.knowledge.KnowledgeTypes;
import com.shenzhenenergy.newplatform.knowledge.storage.FileStorageService;
import com.shenzhenenergy.newplatform.knowledge.storage.StorageReference;
import com.shenzhenenergy.newplatform.persistence.files.FileData;
import com.shenzhenenergy.newplatform.persistence.files.FileMapper;
import com.shenzhenenergy.newplatform.persistence.files.FileRow;
import com.shenzhenenergy.newplatform.persistence.files.FileWriteJobRow;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import com.shenzhenenergy.newplatform.persistence.shared.TransactionMapper;
import com.shenzhenenergy.newplatform.persistence.storage.ContentData;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 仅任务自有回环S3协议替身；两个独立JVM从同一冻结fileId调用真实persistMigration。
 */
public final class S3ConditionalMigrationProbe {
    private static final byte[] BODY = "conditional migration original".getBytes(StandardCharsets.UTF_8);
    private static int checks;

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("worker")) {
            worker(args[1], Path.of(args[2]));
            return;
        }
        Path output = Path.of(args[0]).toAbsolutePath();
        Files.createDirectories(output);
        try (var remote = new Remote()) {
            try {
                twoProcesses(remote, output);
                responses(remote, output);
            } finally {
                Files.write(output.resolve("requests.txt"), remote.requests);
            }
        }
        System.out.println("S3_CONDITIONAL_MIGRATION_PASSED checks=" + checks);
    }

    private static void twoProcesses(Remote remote, Path output) throws Exception {
        var processes = new ArrayList<Process>();
        for (int i = 0; i < 2; i++) {
            Path work = output.resolve("worker-" + i);
            Files.createDirectories(work.resolve("tmp"));
            processes.add(new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin/java").toString(),
                    "-Djava.io.tmpdir=" + work.resolve("tmp"), "-cp", System.getProperty("java.class.path"),
                    S3ConditionalMigrationProbe.class.getName(), "worker", remote.endpoint(), work.toString())
                    .redirectErrorStream(true).redirectOutput(work.resolve("process.log").toFile()).start());
        }
        try {
            for (int i = 0; i < processes.size(); i++) {
                Process process = processes.get(i);
                truth(process.waitFor(40, TimeUnit.SECONDS), "任务自有子JVM在期限内退出");
                equal(0, process.exitValue(), "persistMigration子JVM成功，日志worker-" + i + "/process.log");
            }
        } finally {
            processes.stream().filter(Process::isAlive).forEach(Process::destroyForcibly);
        }
        equal(2, remote.puts.get("/bucket/frozen/same-file").get(), "两个JVM均在缺件后提交PUT");
        equal(1, remote.versions.get("/bucket/frozen/same-file").get(), "同一持久fileId仅生成一个对象版本");
        truth(remote.requests.stream().filter(s -> s.startsWith("PUT /bucket/frozen/same-file "))
                .allMatch(s -> s.endsWith("if-none-match=*")), "两个竞争PUT均携带原子条件头");
    }

    private static void worker(String endpoint, Path output) {
        PersistenceSupport support = support();
        var fileRows = new ConcurrentHashMap<String, FileRow>();
        var jobs = new ConcurrentHashMap<String, FileWriteJobRow>();
        var mapper = (FileMapper) Proxy.newProxyInstance(FileMapper.class.getClassLoader(), new Class<?>[]{FileMapper.class}, (p, m, a) -> switch (m.getName()) {
            case "findFile" -> fileRows.get(a[0]);
            case "insertFile" -> {
                var row = (FileRow) a[0];
                fileRows.put(row.id, row);
                yield 1;
            }
            case "findFileWriteJob" -> jobs.get(a[0]);
            case "insertFileWriteJob", "updateFileWriteJob" -> {
                var row = (FileWriteJobRow) a[0];
                jobs.put(row.id, row);
                yield 1;
            }
            default -> throw new UnsupportedOperationException(m.getName());
        });
        var data = new FileData(mapper, support);
        var reference = reference(endpoint, "frozen/same-file");
        var entry = new KnowledgeTypes.FileEntry("same-file", "original.txt", BODY.length, "text/plain", hash(BODY),
                "migration", "", "MIGRATION", "2026-11-22T00:00:00Z", reference);
        data.createFileWriteJob(entry.id(), entry.ownerId(), "", Map.of("id", entry.id(), "status", "STAGED", "file", support.map(entry)));
        // 默认后端故意设为database：恢复必须使用任务中冻结的S3引用。
        var files = new FileService(data, support, null, output.toString(), 100000, storage(output, support), null, null) {
            @Override
            public Map<String, Object> publicEntry(KnowledgeTypes.FileEntry file) {
                return Map.of("id", file.id());
            }
        };
        var result = files.persistMigration(new Actor("migration", "迁移", List.of(), List.of()), entry.id(), entry.name(), BODY);
        equal("same-file", result.get("id"), "稳定fileId");
        equal("SUCCEEDED", jobs.get("same-file").jobStatus, "竞争后写入回执成功");
        equal(reference, files.entry("same-file").storage(), "冻结存储位置保持不变");
        System.out.println("WORKER_OK checks=" + checks);
    }

    private static void responses(Remote remote, Path output) throws Exception {
        var storage = storage(output.resolve("responses"), support());
        remote.objects.put("/bucket/already-same", BODY.clone());
        conditional(storage, reference(remote.endpoint(), "already-same"), BODY);
        equal(0, remote.versions.getOrDefault("/bucket/already-same", new AtomicInteger()).get(), "412回读相同原件不创建版本");
        remote.objects.put("/bucket/wrong-size", new byte[]{1});
        fails("FILE_INTEGRITY_FAILED", () -> conditional(storage, reference(remote.endpoint(), "wrong-size"), BODY));
        byte[] wrongHash = BODY.clone();
        wrongHash[0] ^= 1;
        remote.objects.put("/bucket/wrong-hash", wrongHash);
        fails("FILE_INTEGRITY_FAILED", () -> conditional(storage, reference(remote.endpoint(), "wrong-hash"), BODY));
        fails("NO_DATA", () -> conditional(storage, reference(remote.endpoint(), "missing-after-412"), BODY));
        conditional(storage, reference(remote.endpoint(), "retry409"), BODY);
        equal(2, remote.puts.get("/bucket/retry409").get(), "ConditionalRequestConflict只重试一次条件PUT");
        equal(1, remote.versions.get("/bucket/retry409").get(), "409重试最终仅创建一版");
        conditional(storage, reference(remote.endpoint(), "committed409"), BODY);
        equal(1, remote.versions.get("/bucket/committed409").get(), "409响应前已提交时重试412并核验，无第二版本");
        fails("DOWNSTREAM_UNAVAILABLE", () -> conditional(storage, reference(remote.endpoint(), "always409"), BODY));
        equal(2, remote.puts.get("/bucket/always409").get(), "持续409在一次重试后明确失败");
        fails("DOWNSTREAM_UNAVAILABLE", () -> conditional(storage, reference(remote.endpoint(), "unrelated409"), BODY));
        equal(1, remote.puts.get("/bucket/unrelated409").get(), "其他409不按条件竞争吞掉");
        fails("FILE_STORAGE_FAILED", () -> conditional(storage, reference(remote.endpoint(), "forbidden"), BODY));
        fails("NO_DATA", () -> conditional(storage, reference(remote.endpoint(), "missing-bucket"), BODY));
        var ordinary = reference(remote.endpoint(), "ordinary");
        storage.write(ordinary, BODY, "text/plain", hash(BODY));
        byte[] changed = "ordinary upload replacement".getBytes(StandardCharsets.UTF_8);
        storage.write(ordinary, changed, "text/plain", hash(changed));
        equal(2, remote.versions.get("/bucket/ordinary").get(), "常规上传继续使用既有无条件PUT");
        truth(remote.requests.stream().filter(s -> s.startsWith("PUT ") && !s.startsWith("PUT /bucket/ordinary "))
                .allMatch(s -> s.endsWith("if-none-match=*")), "所有迁移及重试PUT保持条件头");
    }

    /**
     * 保留旧实现回退只用于先复现红灯；修复后会调用真实新增方法。
     */
    private static void conditional(FileStorageService storage, StorageReference reference, byte[] content) {
        try {
            FileStorageService.class.getMethod("writeMigration", StorageReference.class, byte[].class, String.class, String.class)
                    .invoke(storage, reference, content, "text/plain", hash(content));
        } catch (NoSuchMethodException baseline) {
            storage.write(reference, content, "text/plain", hash(content));
        } catch (InvocationTargetException error) {
            if (error.getCause() instanceof RuntimeException cause) throw cause;
            throw new AssertionError(error.getCause());
        } catch (IllegalAccessException error) {
            throw new AssertionError(error);
        }
    }

    private static FileStorageService storage(Path root, PersistenceSupport support) {
        var secrets = new SecretService(null, "") {
            @Override
            public String resolve(String ref) {
                return "synthetic-fixture-value";
            }
        };
        return new FileStorageService(new ContentData(null, support), secrets, root.toString(), "database", "", "", "", "", true, "", "");
    }

    private static StorageReference reference(String endpoint, String key) {
        return new StorageReference("s3", endpoint, "us-east-1", "bucket", key, true, "DB:fixture.access", "DB:fixture.secret");
    }

    private static PersistenceSupport support() {
        var mapper = (TransactionMapper) Proxy.newProxyInstance(TransactionMapper.class.getClassLoader(), new Class<?>[]{TransactionMapper.class}, (p, m, a) -> null);
        var manager = new AbstractPlatformTransactionManager() {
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
        return new PersistenceSupport(new ObjectMapper(), mapper, new TransactionTemplate(manager));
    }

    private static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static void truth(boolean value, String label) {
        checks++;
        if (!value) throw new AssertionError(label);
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

    private static final class Remote implements AutoCloseable {
        final HttpServer server;
        final java.util.concurrent.ExecutorService executor = Executors.newCachedThreadPool();
        final Map<String, byte[]> objects = new ConcurrentHashMap<>();
        final Map<String, AtomicInteger> versions = new ConcurrentHashMap<>(), puts = new ConcurrentHashMap<>();
        final List<String> requests = java.util.Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch competingReads = new CountDownLatch(2);
        final AtomicInteger initialReads = new AtomicInteger();

        Remote() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::handle);
            server.setExecutor(executor);
            server.start();
        }

        String endpoint() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        void handle(HttpExchange exchange) throws IOException {
            try (exchange) {
                String path = exchange.getRequestURI().getPath(), method = exchange.getRequestMethod();
                String condition = exchange.getRequestHeaders().getFirst("If-None-Match");
                requests.add(method + " " + path + " if-none-match=" + condition);
                if (method.equals("GET")) {
                    if (path.equals("/bucket/frozen/same-file") && initialReads.getAndIncrement() < 2) {
                        competingReads.countDown();
                        try {
                            if (!competingReads.await(20, TimeUnit.SECONDS))
                                throw new IOException("competing reads timed out");
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IOException(e);
                        }
                        error(exchange, 404, "NoSuchKey");
                        return;
                    }
                    byte[] body = objects.get(path);
                    if (body == null) error(exchange, 404, "NoSuchKey");
                    else {
                        exchange.sendResponseHeaders(200, body.length);
                        exchange.getResponseBody().write(body);
                    }
                    return;
                }
                if (!method.equals("PUT")) {
                    error(exchange, 405, "MethodNotAllowed");
                    return;
                }
                byte[] body = exchange.getRequestBody().readAllBytes();
                String encoding = exchange.getRequestHeaders().getFirst("Content-Encoding");
                if (encoding != null && encoding.contains("aws-chunked")) body = decoded(body);
                int attempt = puts.computeIfAbsent(path, k -> new AtomicInteger()).incrementAndGet();
                if (path.equals("/bucket/forbidden")) {
                    error(exchange, 403, "AccessDenied");
                    return;
                }
                if (path.equals("/bucket/missing-bucket")) {
                    error(exchange, 404, "NoSuchBucket");
                    return;
                }
                if (path.equals("/bucket/unrelated409")) {
                    error(exchange, 409, "BucketAlreadyOwnedByYou");
                    return;
                }
                if (path.equals("/bucket/always409") || path.equals("/bucket/retry409") && attempt == 1) {
                    error(exchange, 409, "ConditionalRequestConflict");
                    return;
                }
                if (path.equals("/bucket/committed409") && attempt == 1) {
                    objects.put(path, body);
                    versions.computeIfAbsent(path, k -> new AtomicInteger()).incrementAndGet();
                    error(exchange, 409, "ConditionalRequestConflict");
                    return;
                }
                if (path.equals("/bucket/missing-after-412")) {
                    error(exchange, 412, "PreconditionFailed");
                    return;
                }
                synchronized (this) {
                    if ("*".equals(condition) && objects.containsKey(path)) {
                        error(exchange, 412, "PreconditionFailed");
                        return;
                    }
                    objects.put(path, body);
                    versions.computeIfAbsent(path, k -> new AtomicInteger()).incrementAndGet();
                }
                exchange.getResponseHeaders().set("ETag", "\"synthetic\"");
                exchange.sendResponseHeaders(200, -1);
            }
        }

        void error(HttpExchange exchange, int status, String code) throws IOException {
            byte[] bytes = ("<Error><Code>" + code + "</Code><Message>synthetic</Message></Error>").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/xml");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }

        /**
         * SDK默认校验和使用aws-chunked，协议替身保存解码后的真实对象正文。
         */
        byte[] decoded(byte[] body) throws IOException {
            var output = new java.io.ByteArrayOutputStream();
            int offset = 0;
            while (offset < body.length) {
                int end = offset;
                while (end + 1 < body.length && !(body[end] == '\r' && body[end + 1] == '\n')) end++;
                if (end + 1 >= body.length) throw new IOException("invalid aws-chunked header");
                int size = Integer.parseInt(new String(body, offset, end - offset, StandardCharsets.US_ASCII).split(";", 2)[0], 16);
                if (size == 0) return output.toByteArray();
                offset = end + 2;
                if (offset + size + 2 > body.length) throw new IOException("invalid aws-chunked size");
                output.write(body, offset, size);
                offset += size + 2;
            }
            throw new IOException("missing aws-chunked terminator");
        }

        @Override
        public void close() {
            server.stop(0);
            executor.shutdownNow();
        }
    }
}
