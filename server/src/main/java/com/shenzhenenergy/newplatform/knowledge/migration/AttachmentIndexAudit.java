package com.shenzhenenergy.newplatform.knowledge.migration;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.knowledge.VectorStoreGateway;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeData;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 迁移续办专用索引对账，不改变普通检索、发布或异步入库路径。
 */
@Service
public class AttachmentIndexAudit {
    private final KnowledgeData knowledge;
    private final VectorStoreGateway vectors;

    public AttachmentIndexAudit(KnowledgeData knowledge, VectorStoreGateway vectors) {
        this.knowledge = knowledge;
        this.vectors = vectors;
    }

    /**
     * 仅判断当前精确来源版本已标记成功的索引，外部向量服务不可用时保持失败。
     */
    public boolean incomplete(String resourceId, String documentId, long sourceVersion) {
        var document = knowledge.findDocument(documentId);
        if (document.isEmpty() || !resourceId.equals(document.get().resourceId())) return false;
        var index = document.get().data();
        if (Values.number(index, "sourceVersion", 0) != sourceVersion || !"INDEXED".equals(Values.text(index, "status")))
            return false;
        String generation = Values.text(index, "activeGeneration");
        String collection = Values.text(index, "collection");
        if (generation.isBlank() || collection.isBlank()) return true;
        long expected = knowledge.chunksByGeneration(documentId, generation).stream()
                .filter(chunk -> Values.number(chunk.data(), "sourceVersion", 0) == sourceVersion)
                .filter(chunk -> !"PARENT".equals(Values.text(chunk.data(), "chunkRole"))).count();
        if (expected == 0) return true;
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new ApiException(409, "ATTACHMENT_INDEX_AUDIT_IN_TRANSACTION", "附件索引对账必须在事务外执行");
        return vectors.count(Values.object(index, "indexConfig"), collection, documentId, sourceVersion) != expected;
    }
}
