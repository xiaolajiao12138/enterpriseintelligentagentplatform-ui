package com.shenzhenenergy.newplatform.knowledge.storage;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.SecretService;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

/** 真实S3兼容后端；下载按读取生命周期落地，不把对象存储暴露成POSIX工作目录。 */
public final class S3FileStorage implements FileStorage {
    private final Path root;
    private final SecretService secrets;

    /** SDK只从受控凭证引用取值，运行目录只用于一次读取的临时副本。 */
    public S3FileStorage(Path root, SecretService secrets) { this.root = root; this.secrets = secrets; }

    /** 完整对象写入由S3提供原子可见性，后续由文件服务真实读取核验。 */
    @Override
    public void write(StorageReference reference, byte[] content, String mimeType, String sha256) {
        try (S3Client client = client(reference)) {
            client.putObject(PutObjectRequest.builder().bucket(reference.bucket()).key(reference.key())
                    .contentType(mimeType).metadata(java.util.Map.of("sha256", sha256)).build(), RequestBody.fromBytes(content));
        } catch (S3Exception failure) { throw responseFailure(failure); }
        catch (SdkException failure) { throw new ApiException(502, "DOWNSTREAM_UNAVAILABLE", "S3文件写入连接失败"); }
    }

    /**
     * 迁移原件只允许首次创建；同ID跨进程竞争时由S3条件写入阻止产生重复对象版本。
     */
    public void writeMigration(StorageReference reference, byte[] content, String mimeType, String sha256) {
        try (S3Client client = client(reference)) {
            var request = PutObjectRequest.builder().bucket(reference.bucket()).key(reference.key()).ifNoneMatch("*")
                    .contentType(mimeType).metadata(java.util.Map.of("sha256", sha256)).build();
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    client.putObject(request, RequestBody.fromBytes(content));
                    break;
                } catch (S3Exception failure) {
                    if (failure.statusCode() == 412) break;
                    // S3的条件写入竞争要求重试PutObject；重试仍携带条件头，不退回覆盖写。
                    if (attempt == 0 && failure.statusCode() == 409 && failure.awsErrorDetails() != null
                            && "ConditionalRequestConflict".equals(failure.awsErrorDetails().errorCode())) continue;
                    throw responseFailure(failure);
                }
            }
        } catch (SdkException failure) {
            throw new ApiException(502, "DOWNSTREAM_UNAVAILABLE", "S3文件迁移写入连接失败");
        }
        // 成功PUT和412均用冻结引用核对真实正文；缺对象、大小或摘要不符都不能当作已存在。
        try (MaterializedFile verified = open(reference, content.length, sha256)) {
            verified.path();
        }
    }

    /** 流式落地后核对真实字节；任何失败立即清理临时副本，成功交给句柄关闭。 */
    @Override
    public MaterializedFile open(StorageReference reference, long size, String sha256) {
        Path temporary = null;
        boolean handedOff = false;
        try (S3Client client = client(reference)) {
            Path directory = StorageFiles.directory(root, root.resolve("file-materializations"));
            temporary = Files.createTempFile(directory, "s3-", ".read");
            try (var input = client.getObject(GetObjectRequest.builder().bucket(reference.bucket()).key(reference.key()).build());
                 var output = Files.newOutputStream(temporary)) {
                // 同时检查响应长度和实际读取上限，错误远端对象不能无限占用本地磁盘。
                if (input.response().contentLength() == null || input.response().contentLength() != size)
                    throw new ApiException(502, "FILE_INTEGRITY_FAILED", "S3文件实际大小与元数据不一致");
                byte[] buffer = new byte[65536];
                long total = 0;
                for (int count; (count = input.read(buffer)) != -1;) {
                    total += count;
                    if (total > size) throw new ApiException(502, "FILE_INTEGRITY_FAILED", "S3文件实际大小超过元数据");
                    output.write(buffer, 0, count);
                }
            }
            StorageFiles.verify(temporary, size, sha256);
            handedOff = true;
            return new MaterializedFile(temporary, true);
        } catch (S3Exception failure) { throw responseFailure(failure); }
        catch (SdkException failure) { throw new ApiException(502, "DOWNSTREAM_UNAVAILABLE", "S3文件读取连接失败"); }
        catch (IOException failure) { throw new ApiException(500, "FILE_STORAGE_FAILED", "S3文件本地副本读写失败"); }
        finally {
            if (!handedOff && temporary != null) {
                try { Files.deleteIfExists(temporary); }
                catch (IOException failure) { throw new ApiException(500, "FILE_STORAGE_FAILED", "S3文件失败副本清理失败"); }
            }
        }
    }

    private S3Client client(StorageReference reference) {
        validate(reference);
        String access = secrets.resolve(reference.accessKeyCredentialRef());
        String secret = secrets.resolve(reference.secretKeyCredentialRef());
        if (access.isBlank() || secret.isBlank())
            throw new ApiException(424, "DEPENDENCY_NOT_CONFIGURED", "S3文件存储凭证引用未配置");
        var builder = S3Client.builder().region(Region.of(reference.region()))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(access, secret)))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(reference.pathStyle()).build())
                .httpClientBuilder(UrlConnectionHttpClient.builder().connectionTimeout(Duration.ofSeconds(5)).socketTimeout(Duration.ofSeconds(30)))
                .overrideConfiguration(config -> config.apiCallTimeout(Duration.ofMinutes(2)).apiCallAttemptTimeout(Duration.ofSeconds(45)));
        if (reference.endpoint() != null && !reference.endpoint().isBlank()) builder.endpointOverride(URI.create(reference.endpoint()));
        return builder.build();
    }

    static void validate(StorageReference reference) {
        if (reference.bucket() == null || reference.bucket().isBlank() || reference.key() == null || reference.key().isBlank()
                || reference.region() == null || reference.region().isBlank())
            throw new ApiException(424, "DEPENDENCY_NOT_CONFIGURED", "S3文件存储bucket、region或对象引用未配置");
        if (reference.endpoint() != null && !reference.endpoint().isBlank()) {
            try {
                URI endpoint = URI.create(reference.endpoint());
                if (!("http".equals(endpoint.getScheme()) || "https".equals(endpoint.getScheme())) || endpoint.getHost() == null
                        || endpoint.getUserInfo() != null || endpoint.getQuery() != null || endpoint.getFragment() != null)
                    throw new IllegalArgumentException("S3 endpoint无效");
            } catch (IllegalArgumentException failure) {
                throw new ApiException(400, "VALIDATION_FAILED", "S3文件存储endpoint必须为不含凭证的HTTP(S)地址");
            }
        }
    }

    private ApiException responseFailure(S3Exception failure) {
        if (failure.statusCode() == 404) return new ApiException(404, "NO_DATA", "S3文件对象或bucket不存在");
        if (failure.statusCode() == 401 || failure.statusCode() == 403)
            return new ApiException(502, "FILE_STORAGE_FAILED", "S3文件存储拒绝访问");
        return new ApiException(502, "DOWNSTREAM_UNAVAILABLE", "S3文件存储返回失败，HTTP状态=" + failure.statusCode());
    }
}
