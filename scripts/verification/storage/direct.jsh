/set feedback silent
import com.shenzhenenergy.newplatform.knowledge.*;
import com.shenzhenenergy.newplatform.knowledge.storage.*;
import com.shenzhenenergy.newplatform.core.*;
import com.fasterxml.jackson.databind.*;
import java.nio.file.*;
import java.util.*;
import java.security.*;

int passed = 0;
int failed = 0;
void check(String name, boolean value) { if(value) { passed++; System.out.println("PASS "+name); } else { failed++; System.out.println("FAIL "+name); } }
String digest(byte[] value) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value)); }
String digestUnchecked(byte[] value) { try { return digest(value); } catch(Exception error) { throw new RuntimeException(error); } }
boolean denied(Runnable action, String code) { try { action.run(); return false; } catch(ApiException error) { return code.equals(error.code()); } }

var output = Path.of(System.getProperty("storage.output"));
var data = output.resolve("direct");
Files.createDirectories(data);
var secrets = new SecretService(System.getProperty("storage.app"), new ObjectMapper());
var remote = new FileStorageService(secrets,data.toString(),"s3","http://127.0.0.1:19130","us-east-1",System.getProperty("storage.bucket"),"direct/",true,"FILE:storage.s3.access","FILE:storage.s3.secret");
var files = new FileService(null,null,data.toString(),67108864L,remote);
var work = files.workingDirectory("direct-run");
check("S3工作目录仍是独立本地POSIX目录",Files.isDirectory(work) && work.startsWith(data.resolve("workspaces")));
var body = "storage direct content".getBytes(java.nio.charset.StandardCharsets.UTF_8);
var reference = remote.newReference(UUID.randomUUID().toString());
remote.write(reference,body,"text/plain",digest(body));
var lease = remote.open(reference,body.length,digest(body));
var temporary = lease.path();
check("S3真实读取落地到有生命周期副本",temporary.startsWith(data.resolve("file-materializations")) && Arrays.equals(Files.readAllBytes(temporary),body));
lease.close();
lease.close();
check("S3句柄幂等关闭删除副本",!Files.exists(temporary));
check("S3错误摘要拒绝且清理失败副本",denied(()->remote.open(reference,body.length,"0".repeat(64)),"FILE_INTEGRITY_FAILED") && Files.list(data.resolve("file-materializations")).findAny().isEmpty());
var local = new FileStorageService(data.toString());
var localReference = local.newReference(UUID.randomUUID().toString());
local.write(localReference,body,"text/plain",digest(body));
var localLease = local.open(localReference,body.length,digest(body));
var localPath = localLease.path();
localLease.close();
check("本地句柄关闭保留持久文件",Files.isRegularFile(localPath));
Files.write(localPath,"storage direct contenX".getBytes(java.nio.charset.StandardCharsets.UTF_8));
check("本地真实摘要拒绝同长度损坏",denied(()->local.open(localReference,body.length,digestUnchecked(body)),"FILE_INTEGRITY_FAILED"));

var oldJson = "{\"id\":\"legacy\",\"name\":\"a.txt\",\"size\":1,\"mimeType\":\"text/plain\",\"sha256\":\"hash\",\"ownerId\":\"alice\",\"runId\":\"\",\"category\":\"UPLOAD\",\"createdAt\":\"2026-01-01T00:00:00Z\"}";
var legacy = new ObjectMapper().readValue(oldJson,KnowledgeTypes.FileEntry.class);
check("Jackson兼容缺少storage的历史记录",legacy.storage()==null && legacy.id().equals("legacy"));
var stale = data.resolve("file-materializations/s3-stale.read");
var keep = data.resolve("file-materializations/keep.txt");
var outside = output.resolve("outside.txt");
Files.writeString(stale,"stale");
Files.writeString(keep,"keep");
Files.writeString(outside,"outside");
var link = data.resolve("file-materializations/s3-link.read");
Files.createSymbolicLink(link,outside);
local.cleanupInterruptedReads();
check("启动回收仅匹配普通临时文件不跟随链接",!Files.exists(stale) && Files.exists(keep) && Files.isSymbolicLink(link) && Files.readString(outside).equals("outside") && Files.exists(localPath));
var linkedRoot = output.resolve("linked-runtime");
Files.createDirectories(linkedRoot);
Files.createSymbolicLink(linkedRoot.resolve("file-materializations"),data.resolve("file-materializations"));
check("启动拒绝被替换的副本目录符号链接",denied(()->new FileStorageService(linkedRoot.toString()).cleanupInterruptedReads(),"VALIDATION_FAILED"));
System.out.println("STORAGE_DIRECT_RESULT passed="+passed+" failed="+failed);
/exit
