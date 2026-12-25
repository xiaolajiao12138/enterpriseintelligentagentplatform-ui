package com.shenzhenenergy.newplatform.knowledge;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.CredentialCipher;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import com.shenzhenenergy.newplatform.persistence.storage.ContentData;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;

/**
 * 知识库维护者只可新建随机命名的向量凭证，不能覆盖平台命名凭证。
 */
@Service
public class KnowledgeVectorCredentials {
    private final AccessService access;
    private final AssetData assets;
    private final ContentData content;
    private final CredentialCipher cipher;

    public KnowledgeVectorCredentials(AccessService access, AssetData assets, ContentData content,
                                      @Value("${platform.credentials.encryption-key:}") String encryptionKey) {
        this.access = access;
        this.assets = assets;
        this.content = content;
        this.cipher = new CredentialCipher(encryptionKey);
    }

    /**
     * 引用只允许专用命名空间；目标摘要固定，不能把已知引用转发到其他地址。
     */
    public static void validateReference(String reference, String type, String url) {
        if (!reference.matches("DB:knowledge\\.vector\\.[0-9a-f]{64}\\.[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
            throw new ApiException(400, "VALIDATION_FAILED", "自定义连接请使用本页保存的专用向量密钥");
        if (!reference.startsWith("DB:knowledge.vector." + target(type, url) + "."))
            throw new ApiException(400, "VECTOR_CREDENTIAL_TARGET_MISMATCH", "向量库类型或地址已改变，请重新保存该连接的密钥");
    }

    private static String target(String type, String url) {
        String origin = KnowledgeVectorSettings.endpointIdentity(type, url);
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(origin.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256不可用", e);
        }
    }

    /**
     * 返回引用，不返回密钥；编辑资格和新建资格分别校验。
     */
    public String save(Actor actor, String resourceId, String vectorType, String vectorUrl, String value) {
        if (actor.apiKey()) throw new ApiException(403, "PERMISSION_DENIED", "API Key不能保存知识库连接密钥");
        if (resourceId == null || resourceId.isBlank()) access.requireCapability(actor, "RESOURCE_CREATE");
        else {
            access.require(actor, resourceId, "EDIT");
            if (!"KNOWLEDGE".equals(Values.text(assets.getResource(resourceId).data(), "type")))
                throw new ApiException(400, "VALIDATION_FAILED", "连接密钥只能用于知识库资源");
        }
        if (value == null || value.isBlank() || value.length() > 16384)
            throw new ApiException(400, "VALIDATION_FAILED", "密钥不能为空且长度不能超过16384个字符");
        String type = vectorType == null || vectorType.isBlank() ? "QDRANT" : vectorType.strip();
        String url = vectorUrl == null ? "" : vectorUrl.strip();
        KnowledgeVectorSettings.validateEndpoint(type, url);
        if ("PGVECTOR".equals(type)) KnowledgeVectorSettings.postgresCredential(value);
        String name = "knowledge.vector." + target(type, url) + "." + Values.id();
        // 专用AAD使通用SecretService即使知道引用也不能解开该密文。
        content.saveCredential(name, cipher.encrypt("KNOWLEDGE_VECTOR:" + name, value));
        return "DB:" + name;
    }

    /**
     * 运行时再次按密文绑定的类型和地址定位密钥，不接受全局凭证别名。
     */
    public String resolve(Map<String, Object> config) {
        String reference = Values.text(config, "qdrantCredentialRef");
        validateReference(reference, KnowledgeVectorSettings.type(config), Values.text(config, "qdrantUrl"));
        String name = reference.substring(3);
        String encrypted = content.findCredential(name).orElseThrow(() ->
                new ApiException(424, "DEPENDENCY_NOT_CONFIGURED", "自定义向量连接密钥未配置"));
        return cipher.decrypt("KNOWLEDGE_VECTOR:" + name, encrypted);
    }
}
