package com.shenzhenenergy.newplatform.runtime;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.knowledge.KnowledgeService;
import java.util.*;
import org.springframework.stereotype.Service;

@Service
public final class CreationKnowledgeActions {
    private final KnowledgeService knowledge;
    public CreationKnowledgeActions(KnowledgeService knowledge){this.knowledge=knowledge;}
    public Map<String,Object> status(Actor actor,String resource,String document){return knowledge.creationProcessing(actor,resource,document);}
    public KnowledgeService.PreparedDocument prepare(Actor actor,Map<String,Object> payload) {
        if(!Boolean.TRUE.equals(payload.get("shareConfirmed")))throw new ApiException(422,"MATERIAL_SHARING_REQUIRED","须明确确认将所选个人文件共享至知识库");
        return knowledge.prepareDocument(actor,UsageService.text(payload,"fileId"));
    }
    public Map<String,Object> save(Actor actor,Map<String,Object> payload,KnowledgeService.PreparedDocument prepared) {
        String target=UsageService.text(payload,"resourceId");var saved=knowledge.persistPreparedDocument(actor,target,prepared,null);
        return Map.of("targetId",target,"documentId",saved.get("id"),"jobId",saved.get("jobId"),"fileId",prepared.fileId(),"processingStatus",saved.get("status"),"notice","材料共享及入库任务已提交；解析和索引状态须继续独立核对，不代表已可检索。");
    }
}
