package com.shenzhenenergy.newplatform.integration.gims.common.investment;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 办理指引草稿与业务入参。外部字段保留业务方提供的原始拼写。
 */
public final class HandlingGuideContracts {
    private HandlingGuideContracts() {
    }

    /**
     * 办理指引创建及其可选材料清单；材料清单由平台单独调用相关材料接口。
     */
    public record Payload(String userId, String templateName, String projectCategory, String jobResponsibilities,
                          List<Guide> handlingGuideList, List<Contact> handlingGuideContactList,
                          List<SingleFusion> handlingGuideSingleFusionList,
                          List<MultipleFusion> handlingGuidemultipleFusionList,
                          List<RelevantDocument> billMaterials) {
        /**
         * 兼容旧调用方未携带材料清单的八字段构造。
         */
        public Payload(String userId, String templateName, String projectCategory, String jobResponsibilities,
                       List<Guide> handlingGuideList, List<Contact> handlingGuideContactList,
                       List<SingleFusion> handlingGuideSingleFusionList,
                       List<MultipleFusion> handlingGuidemultipleFusionList) {
            this(userId, templateName, projectCategory, jobResponsibilities, handlingGuideList,
                    handlingGuideContactList, handlingGuideSingleFusionList, handlingGuidemultipleFusionList, List.of());
        }
    }

    /**
     * id 由程序分配；filterName/filterUrl 保留原拼写；templateItemId 仅兼容历史入参，外发时移除，由接口填充。
     */
    public record Guide(Integer id, Long templateItemId, String operatingInstructions, String videoName,
                        String videoUrl,
                        String filterName, String filterUrl, Integer sort) {
    }

    /**
     * 新建请求使用本次提交内的步骤 id 关联联系人；平台电话字段为 phone，外发创建时映射为业务原拼写 phome。
     */
    public record Contact(Integer handlingGuideId, String departmentId, String departmentName,
                          String userId, String userName, String phone) {
    }

    /**
     * type: 0 前置条件、1 注意事项、2 交付成果；templateItemId 由业务接口填充。
     */
    public record SingleFusion(Long templateItemId, String content, Integer sort, Integer type) {
    }

    /**
     * type: 0 关联制度、1 单个关联流程节点；templateItemId 由业务接口填充，remarks 仅兼容原协议，提交固定为 null。
     */
    public record MultipleFusion(Long templateItemId, String name, String linkUrl, String remarks, Integer type) {
    }

    /**
     * 材料清单条目；fileUrl 可为空，只有文档明确提供地址时才填写。
     */
    public record RelevantDocument(String fileName, String fileUrl) {
    }

    /**
     * 外部 /rest/createRelevantDocuments 接口请求；每个投资类型单独提交。
     */
    public record RelevantDocumentsRequest(String userId, String templateName, String projectCategory,
                                           String projectPhaseName, String jobResponsibilities,
                                           List<RelevantDocument> list) {
    }

    /**
     * 来源只记录真实已读取附件和可核对的原文片段。
     */
    public record Evidence(String fieldPath, String fileId, String fileName, String quote) {
    }

    /**
     * 阶段、来源和接入状态属于内部草稿元数据，不能原样作为外部保存入参。
     */
    public record Draft(String formType, String draftId, String status, String projectStage,
                        String connectionStatus, String idBindingStatus, Payload request,
                        List<Evidence> sources, List<String> warnings, Map<String, Object> formDefinition,
                        List<String> templateNames) {
        public Draft(String formType, String draftId, String status, String projectStage,
                     String connectionStatus, String idBindingStatus, Payload request,
                     List<Evidence> sources, List<String> warnings, Map<String, Object> formDefinition) {
            this(formType, draftId, status, projectStage, connectionStatus, idBindingStatus,
                    request, sources, warnings, formDefinition, null);
        }

        /**
         * 兼容尚未迁移到 Skill 表单定义的历史调用。
         */
        public Draft(String formType, String draftId, String status, String projectStage,
                     String connectionStatus, String idBindingStatus, Payload request,
                     List<Evidence> sources, List<String> warnings) {
            this(formType, draftId, status, projectStage, connectionStatus, idBindingStatus,
                    request, sources, warnings, null);
        }
    }

    /**
     * 页面显式确认后的请求；内部元数据不转发到外部业务接口。
     */
    public record Confirmation(String tenantId, String userId, String draftId, boolean confirmed,
                               String projectStage, Payload request, List<String> templateNames) {
        public Confirmation(String tenantId, String userId, String draftId, boolean confirmed,
                            String projectStage, Payload request) {
            this(tenantId, userId, draftId, confirmed, projectStage, request, null);
        }
    }

    /**
     * 多选类型仅存在平台封装中；每次外部创建仍使用 Payload 的单个 templateName。
     */
    public record SubmissionLookup(String tenantId, String userId, String draftId) {
    }

    /**
     * 人工草稿与业务创建分开保存；同一轮可以生成多份草稿。
     */
    public record DraftLookup(String tenantId, String userId, String sessionId, String runId, String draftId) {
    }

    public record DraftStorageRequest(String tenantId, String userId, String sessionId, String runId,
                                      String draftId, Draft draft) {
    }

    /**
     * DRAFT_SAVED 只代表平台草稿已落库，不代表已创建外部业务记录。
     */
    public record DraftStorageResult(String status, String message, String sessionId, String runId,
                                     String draftId, Instant savedAt, Draft draft) {
    }

    /**
     * 页面按模板和类别查询候选；身份字段只用于平台鉴权，不传给业务查询接口。
     */
    public record TemplateItemsQuery(String tenantId, String userId, String templateName, String projectCategory) {
    }

    /**
     * 同名工作内容可出现在不同阶段，必须按二者组合识别。
     */
    public record TemplateItem(String workContent, String projectStageName) {
    }

    public record TemplateItemsResult(String status, String message, String externalCode,
                                      String templateName, String projectCategory, List<TemplateItem> list) {
    }

    /**
     * 创建权限独立于用户登录和人工确认；只有 ALLOWED 且 allowed=true 才可创建。
     */
    public record PermissionResult(String status, boolean allowed, String message, String externalCode) {
    }

    /**
     * 联系人选择器只读查询，身份由网关注入，不接受模型提供的组织人员标识。
     */
    public record DepartmentQuery(String param) {
    }

    public record ContactQuery(String departmentIds, String displayName, Integer page, Integer size) {
    }

    public record DepartmentOption(String id, String name, String fullName, String parentName) {
    }

    public record ContactOption(String userId, String displayName, String phone, String departmentNames) {
    }

    public record DepartmentResult(String status, String message, List<DepartmentOption> list, boolean truncated) {
    }

    public record ContactResult(String status, String message, List<ContactOption> list,
                                String departmentIds, String displayName, int page, int size, boolean hasMore) {
    }

    /**
     * UNKNOWN 表示请求可能已落库，不能自动重试新增。
     */
    public record SaveItem(String draftId, String templateName, String status, String message, String externalCode) {
    }

    /**
     * PARTIAL 表示部分记录已创建；与 SAVED/UNKNOWN 一样禁止整批重复创建。
     */
    public record SaveResult(String draftId, String status, String message, String externalCode, List<SaveItem> items) {
        public SaveResult(String draftId, String status, String message, String externalCode) {
            this(draftId, status, message, externalCode, List.of());
        }
    }
}
