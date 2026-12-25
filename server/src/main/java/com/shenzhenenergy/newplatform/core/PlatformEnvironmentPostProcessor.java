package com.shenzhenenergy.newplatform.core;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.env.OriginTrackedMapPropertySource;
import org.springframework.boot.origin.OriginTrackedResource;
import org.springframework.boot.origin.TextResourceOrigin;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import java.util.LinkedHashMap;
import java.util.Map;

import static java.util.Map.entry;

/**
 * 将既有部署变量映射为 Spring 属性，配置文件使用直接值。
 */
public final class PlatformEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {
    private static final Map<String, String> LOG_QUERY_VARIABLES = Map.of(
            "NEWPLATFORM_LOG_QUERY_ENABLED", "platform.operations.log-query.enabled",
            "NEWPLATFORM_LOG_QUERY_PATH", "platform.operations.log-query.path",
            "NEWPLATFORM_LOG_QUERY_FILE", "platform.operations.log-query.file",
            "NEWPLATFORM_LOG_QUERY_KEY", "platform.operations.log-query.key");
    private static final Map<String, String> LEGACY_VARIABLES = Map.ofEntries(
            entry("NEWPLATFORM_PORT", "server.port"),
            entry("NEWPLATFORM_BIND_ADDRESS", "server.address"),
            entry("NEWPLATFORM_DB_URL", "spring.datasource.url"),
            entry("POSTGRES_USER", "spring.datasource.username"),
            entry("POSTGRES_PASSWORD", "spring.datasource.password"),
            entry("NEWPLATFORM_DATA_DIR", "platform.runtime-directory"),
            entry("NEWPLATFORM_IDENTITY_MODE", "platform.identity-mode"),
            entry("NEWPLATFORM_BOOTSTRAP_ADMIN_USER_ID", "platform.bootstrap-admin-user-id"),
            entry("NEWPLATFORM_MEMORY_EMBEDDING_MODEL_ID", "platform.memory.embedding-model-id"),
            entry("NEWPLATFORM_MEMORY_QDRANT_URL", "platform.memory.qdrant-url"),
            entry("NEWPLATFORM_MEMORY_QDRANT_CREDENTIAL_REF", "platform.memory.qdrant-credential-ref"),
            entry("NEWPLATFORM_DOCLING_BASE_URL", "platform.knowledge.docling.base-url"),
            entry("NEWPLATFORM_DOCLING_API_KEY", "platform.knowledge.docling.api-key"),
            entry("NEWPLATFORM_DOCLING_REQUEST_TIMEOUT_SECONDS", "platform.knowledge.docling.request-timeout-seconds"),
            entry("NEWPLATFORM_DOCLING_POLL_INTERVAL_MILLIS", "platform.knowledge.docling.poll-interval-millis"),
            entry("NEWPLATFORM_DOCLING_DOCUMENT_TIMEOUT", "platform.knowledge.docling.document-timeout"),
            entry("NEWPLATFORM_DOCLING_DO_OCR", "platform.knowledge.docling.do-ocr"),
            entry("NEWPLATFORM_DOCLING_FORCE_OCR", "platform.knowledge.docling.force-ocr"),
            entry("NEWPLATFORM_DOCLING_OCR_PRESET", "platform.knowledge.docling.ocr-preset"),
            entry("NEWPLATFORM_DOCLING_OCR_LANG", "platform.knowledge.docling.ocr-lang"),
            entry("NEWPLATFORM_DOCLING_DO_TABLE_STRUCTURE", "platform.knowledge.docling.do-table-structure"),
            entry("NEWPLATFORM_DOCLING_TABLE_MODE", "platform.knowledge.docling.table-mode"),
            entry("NEWPLATFORM_KNOWLEDGE_QDRANT_URL", "platform.knowledge.qdrant-url"),
            entry("NEWPLATFORM_KNOWLEDGE_VECTOR_TYPE", "platform.knowledge.vector.type"),
            entry("NEWPLATFORM_KNOWLEDGE_VECTOR_URL", "platform.knowledge.vector.url"),
            entry("NEWPLATFORM_KNOWLEDGE_VECTOR_API_KEY", "platform.knowledge.vector.api-key"),
            entry("NEWPLATFORM_KNOWLEDGE_VECTOR_CREDENTIAL_REF", "platform.knowledge.vector.credential-ref"),
            entry("NEWPLATFORM_KNOWLEDGE_VECTOR_USERNAME", "platform.knowledge.vector.username"),
            entry("NEWPLATFORM_KNOWLEDGE_VECTOR_PASSWORD", "platform.knowledge.vector.password"),
            entry("NEWPLATFORM_INVESTMENT_PERMISSION_ENUM_ITEM", "platform.investment-permission.enum-item"),
            entry("NEWPLATFORM_INVESTMENT_PERMISSION_PROJECT_CODE_TYPE", "platform.investment-permission.project-code-type"),
            entry("NEWPLATFORM_FILES_BACKEND", "platform.files.backend"),
            entry("NEWPLATFORM_FILES_S3_ENDPOINT", "platform.files.s3.endpoint"),
            entry("NEWPLATFORM_FILES_S3_REGION", "platform.files.s3.region"),
            entry("NEWPLATFORM_FILES_S3_BUCKET", "platform.files.s3.bucket"),
            entry("NEWPLATFORM_FILES_S3_PREFIX", "platform.files.s3.prefix"),
            entry("NEWPLATFORM_FILES_S3_PATH_STYLE", "platform.files.s3.path-style"),
            entry("NEWPLATFORM_FILES_S3_ACCESS_KEY_CREDENTIAL_REF", "platform.files.s3.access-key-credential-ref"),
            entry("NEWPLATFORM_FILES_S3_SECRET_KEY_CREDENTIAL_REF", "platform.files.s3.secret-key-credential-ref"),
            entry("NEWPLATFORM_USERHUB_BASE_URL", "platform.userhub.base-url"),
            entry("NEWPLATFORM_USERHUB_AUTHENTICATION", "platform.userhub.authentication"),
            entry("NEWPLATFORM_USERHUB_CREDENTIAL_REF", "platform.userhub.credential-ref"),
            entry("NEWPLATFORM_USERHUB_DEPARTMENT_SYNC_CRON", "platform.userhub.department-sync-cron"),
            entry("NEWPLATFORM_USERHUB_DEPARTMENT_SYNC_ZONE", "platform.userhub.department-sync-zone"),
            entry("NEWPLATFORM_INVESTMENT_PERMISSION_BASE_URL", "agent.external-api.base-url"),
            entry("EXTERNAL_API_AK", "agent.external-api.ak"),
            entry("EXTERNAL_API_SK", "agent.external-api.sk")
    );

    @Override
    public int getOrder() {
        return ConfigDataEnvironmentPostProcessor.ORDER + 1;
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        var sources = environment.getPropertySources();
        Map<String, Object> logQuery = new LinkedHashMap<>();
        LOG_QUERY_VARIABLES.forEach((variable, property) -> {
            String value = environment.getProperty(variable);
            if (value != null) logQuery.put(property, value);
        });
        if (!logQuery.isEmpty()) {
            sources.addAfter(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                    new MapPropertySource("日志查询环境变量", logQuery));
        }
        Map<String, String> profileSources = new LinkedHashMap<>();
        for (var source : sources) {
            if (!(source instanceof OriginTrackedMapPropertySource yaml)) continue;
            String[] properties = yaml.getPropertyNames();
            if (properties.length == 0 || !(yaml.getOrigin(properties[0]) instanceof TextResourceOrigin origin))
                continue;
            var resource = origin.getResource();
            if (resource instanceof OriginTrackedResource tracked) resource = tracked.getResource();
            String filename = resource.getFilename();
            boolean local = "application-local.yml".equals(filename);
            boolean prod = "application-prod.yml".equals(filename);
            boolean embedded = "application.yml".equals(filename) && resource instanceof ClassPathResource;
            if (!local && !prod && !embedded) continue;

            Map<String, Object> overrides = new LinkedHashMap<>();
            LEGACY_VARIABLES.forEach((variable, property) -> {
                if (source.containsProperty(property)) {
                    String value = environment.getProperty(variable);
                    if (value != null) overrides.put(property, value);
                }
            });
            if (!overrides.isEmpty()) {
                sources.addBefore(source.getName(), new MapPropertySource("平台环境变量 " + source.getName(), overrides));
            }
            if (local || prod) profileSources.put(source.getName(), filename);
        }

        // 继续在声明继承的 profile 内使用已经完成覆盖的个人记忆配置。
        profileSources.forEach((sourceName, filename) -> {
            var source = sources.get(sourceName);
            Map<String, Object> defaults = new LinkedHashMap<>();
            String knowledgeUrl = "platform.knowledge.qdrant-url";
            if (!source.containsProperty(knowledgeUrl)) {
                defaults.put(knowledgeUrl, environment.getProperty("NEWPLATFORM_KNOWLEDGE_QDRANT_URL",
                        environment.getProperty("platform.memory.qdrant-url", "")));
            }
            String credentialRef = "platform.knowledge.vector.credential-ref";
            if ("application-local.yml".equals(filename) && !source.containsProperty(credentialRef)) {
                defaults.put(credentialRef, environment.getProperty("NEWPLATFORM_KNOWLEDGE_VECTOR_CREDENTIAL_REF",
                        environment.getProperty("platform.memory.qdrant-credential-ref", "")));
            }
            if (!defaults.isEmpty()) {
                sources.addBefore(sourceName, new MapPropertySource("平台继承配置 " + sourceName, defaults));
            }
        });
    }
}
