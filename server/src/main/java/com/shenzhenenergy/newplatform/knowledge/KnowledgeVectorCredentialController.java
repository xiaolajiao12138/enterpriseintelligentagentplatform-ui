package com.shenzhenenergy.newplatform.knowledge;

import com.shenzhenenergy.newplatform.identity.IdentityService;
import com.shenzhenenergy.newplatform.operations.ManagementAudit;
import com.shenzhenenergy.newplatform.operations.OperationAudit;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.Map;

/**
 * 自定义连接的专用秘密入口；资源保存仍只接收加密凭证引用。
 */
@RestController
public class KnowledgeVectorCredentialController {
    private final IdentityService identity;
    private final KnowledgeVectorCredentials credentials;
    private final ManagementAudit audit;

    public KnowledgeVectorCredentialController(IdentityService identity, KnowledgeVectorCredentials credentials, ManagementAudit audit) {
        this.identity = identity;
        this.credentials = credentials;
        this.audit = audit;
    }

    @PostMapping("/api/knowledge-vector-credentials")
    public Mono<Map<String, String>> save(ServerWebExchange exchange, @RequestBody Input input) {
        return Mono.fromCallable(() -> {
                    var actor = identity.require(exchange);
                    String reference = audit.record(actor, "KNOWLEDGE_VECTOR_CREDENTIAL_CREATE", "KNOWLEDGE_VECTOR_CREDENTIAL", "",
                            () -> credentials.save(actor, input.resourceId(), input.vectorType(), input.vectorUrl(), input.value()),
                            saved -> new OperationAudit.Target("KNOWLEDGE_VECTOR_CREDENTIAL", saved.substring(saved.lastIndexOf('.') + 1), null, null, null, null));
                    return Map.of("credentialRef", reference);
                })
                .subscribeOn(Schedulers.boundedElastic());
    }

    // 覆盖record默认toString，避免意外调试输出密钥。
    public record Input(String resourceId, String vectorType, String vectorUrl, String value) {
        @Override
        public String toString() {
            return "KnowledgeVectorCredentialInput[redacted]";
        }
    }
}
