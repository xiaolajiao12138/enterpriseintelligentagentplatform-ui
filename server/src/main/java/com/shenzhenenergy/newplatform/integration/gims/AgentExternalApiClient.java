package com.shenzhenenergy.newplatform.integration.gims;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.shenzhenenergy.newplatform.integration.gims.agent.model.dto.ExternalApiRequestContext;
import com.shenzhenenergy.newplatform.integration.gims.common.capitalreport.OverseasProjectFundsResponse;
import com.shenzhenenergy.newplatform.integration.gims.common.capitalreport.ProjectDetailsTableResponse;
import com.shenzhenenergy.newplatform.integration.gims.common.context.CallerContext;
import com.shenzhenenergy.newplatform.integration.gims.common.context.CallerContextHeaders;
import com.shenzhenenergy.newplatform.integration.gims.common.error.AgentPlatformErrorCode;
import com.shenzhenenergy.newplatform.integration.gims.common.error.AgentPlatformException;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.ApiReturnOfSelectPageQueryUsermanageImportStructure;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.CreateAndPutProjectInformationResponse;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.CreateAndPutProjectInformationResult;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.DepartmentInfoVoUsermanageImportStructure;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.GetAttachmentCollectionRequest;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.GetAttachmentCollectionResponse;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.GetContractTotalDataResponse;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.GetOvBasicInformationRequest;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.GetOvBasicInformationResponse;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.GetOvProjectInfoShareholdersResponse;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.GetOvProjectProgressResponse;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.GetOverseasProjectFundsNewData;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.GetOverseasProjectFundsNewResponse;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.GetParameterKeyValueResponse;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.GetPermissionLogicResponse;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.GetProjectCodeAndNameResponse;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.GetProjectPhaseResponse;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.GetSerialNobyCodeRequest;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.GetSerialNobyCodeResponse;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.GetTemplateConfigurationRequest;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.GetTemplateConfigurationResponse;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.GetUserIamResponse;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.InitialResearchParamStructure;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.InitialResearchResStructure;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.PermissionLogicParamStructure;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.ProjectInfoParamStructure;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.PubKmFileEntity;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.QueryContractDataNewResponse;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.QueryDepartmentBodyUsermanageImportStructure;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.ResponseBodyStructure;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.SelectPageQueryBodyUsermanageImportStructure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import org.springframework.web.util.UriComponents;
import org.springframework.web.util.UriComponentsBuilder;
import org.springframework.web.util.UriUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.YearMonth;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

/**
 * Agent Service 外部业务接口客户端，统一封装调用前缀和各方法的下游路由。
 */
@Service
public class AgentExternalApiClient {

    private static final Logger log = LoggerFactory.getLogger(AgentExternalApiClient.class);

    /**
     * 外部业务接口响应的最大内存缓冲，覆盖完整部门树等大 JSON 响应，同时避免无限制聚合。
     */
    private static final int EXTERNAL_API_MAX_IN_MEMORY_BYTES = 16 * 1024 * 1024;

    /**
     * 查询项目详细信息接口路由，对应投资发展平台 getProjectInof。
     */
    private static final String GET_PROJECT_INOF_ROUTE = "/gims/rest/getProjectInof";

    /**
     * 项目信息创建或修改接口路由，对应投资发展平台 createAndPutProjectInformation。
     */
    private static final String CREATE_AND_PUT_PROJECT_INFORMATION_ROUTE = "/gims/rest/createAndPutProjectInformation";

    /**
     * 获取用户名下项目编码接口路由，对应投资发展平台 getPermissionLogic。
     */
    private static final String GET_PERMISSION_LOGIC_ROUTE = "/gims/rest/getPermissionLogic";

    /**
     * 按 IAM 用户唯一标识查询用户信息接口路由，对应投资发展平台 getUserIam。
     */
    private static final String GET_USER_IAM_ROUTE = "/gims/rest/getUserIam";

    /**
     * 查询所有部门信息接口路由，对应用户管理平台 queryDepartment。
     */
    private static final String QUERY_DEPARTMENT_ROUTE = "/userhub/rest/queryDepartment";

    /**
     * 根据部门 ID 分页查询部门人员接口路由，对应用户管理平台 selectPageQuery。
     */
    private static final String SELECT_PAGE_QUERY_ROUTE = "/userhub/rest/selectPageQuery";

    /**
     * 根据开发单位编码生成完整新项目编码接口路由。
     */
    private static final String GET_SERIAL_NO_BY_CODE_ROUTE = "/gims/rest/createProjectCode";

    /**
     * 查询项目编码和项目名称接口路由。
     */
    private static final String GET_PROJECT_CODE_ALL_ROUTE = "/gims/rest/getProjectCodeAll";

    /**
     * 获取境外项目资金汇总接口，对应投资发展平台 getOverseasProjectFunds。
     */
    private static final String GET_OVERSEAS_PROJECT_FUNDS_ROUTE = "/gims/rest/getOverseasProjectFunds";

    /**
     * 查询合同签署和支付总额接口，对应投资发展平台 getcontractTotalData。
     */
    private static final String GET_CONTRACT_TOTAL_DATA_ROUTE = "/gims/rest/getcontractTotalData";

    /**
     * 查询合同明细接口，对应投资发展平台 queryContractDataNew。
     */
    private static final String QUERY_CONTRACT_DATA_NEW_ROUTE = "/gims/rest/queryContractDataNew";

    /**
     * 查询新版境外项目资金汇总接口，对应投资发展平台 getOverseasProjectFundsNew。
     */
    private static final String GET_OVERSEAS_PROJECT_FUNDS_NEW_ROUTE = "/gims/rest/getOverseasProjectFundsNew";

    /**
     * 获取项目科目明细接口，对应投资发展平台 getProjectDetailsTable。
     */
    private static final String GET_PROJECT_DETAILS_TABLE_ROUTE = "/gims/rest/getProjectDetailsTable";

    /**
     * 按项目编码查询附件集合接口路由。
     */
    private static final String GET_ATTACHMENT_COLLECTION_ROUTE = "/gims/rest/getAttachmentCollection";

    /**
     * 分页查询海外项目基本信息接口路由。
     */
    private static final String GET_OV_BASIC_INFORMATION_ROUTE = "/gims/rest/getOvBasicInformation";

    /**
     * 按项目编码查询海外项目股东信息接口路由。
     */
    private static final String GET_OV_PROJECT_INFO_SHAREHOLDERS_ROUTE = "/gims/rest/getOvProjectInfoShareholders";

    /**
     * 查询海外全生命周期字段中文解释接口路由。
     */
    private static final String GET_PARAMETER_KEY_VALUE_ROUTE = "/gims/rest/getParameterKeyValue";

    /**
     * 根据项目编码查询当前项目阶段接口路由。
     */
    private static final String GET_PROJECT_PHASE_ROUTE = "/gims/rest/getProjectPhase";

    /**
     * 根据项目编码查询各项目阶段进展接口路由。
     */
    private static final String GET_OV_PROJECT_PROGRESS_ROUTE = "/gims/rest/getOvProjectProgress";

    /**
     * 查询项目模板配置项数据接口路由。
     */
    private static final String GET_TEMPLATE_CONFIGURATION_ROUTE = "/gims/rest/getTemplateConfiguration";

    /**
     * 按知识库分类领域编码查询文档，对应投资发展平台 getLoadDocData。
     */
    private static final String GET_LOAD_DOC_DATA_ROUTE = "/gims/rest/getLoadDocData";

    /**
     * 外部接口访问标识请求头。
     */
    private static final String ACCESS_KEY_HEADER = "ak";

    /**
     * 外部接口请求时间戳请求头。
     */
    private static final String TIMESTAMP_HEADER = "timestamp";

    /**
     * 外部接口 MD5 签名请求头。
     */
    private static final String SIGNATURE_HEADER = "signature";

    private final WebClient webClient;
    private final String baseUrl;
    private final String accessKey;
    private final String secretKey;
    private final ObjectMapper objectMapper;

    /**
     * 注入外部业务系统调用前缀，并使用直连 WebClient 访问外部业务系统。
     *
     * @param webClientBuilder 新平台统一的 WebClient 构建器。
     * @param baseUrl          GIMS/用户管理统一调用前缀。
     * @param accessKey        外部接口访问标识，沿用 agent.external-api.ak 配置。
     * @param secretKey        仅用于本地计算签名，沿用 agent.external-api.sk 配置，禁止作为请求头传递或写入日志。
     * @param objectMapper     JSON 解析器，用于把原平台 result 字符串转换为结构化返参。
     */
    public AgentExternalApiClient(@Qualifier("platformWebClientBuilder") WebClient.Builder webClientBuilder,
                                  @Value("${agent.external-api.base-url:https://gims.sec.com.cn}") String baseUrl,
                                  @Value("${agent.external-api.ak:${EXTERNAL_API_AK:deepEnergyWisdom}}") String accessKey,
                                  @Value("${agent.external-api.sk:${EXTERNAL_API_SK:}}") String secretKey,
                                  ObjectMapper objectMapper) {
        this.baseUrl = normalizeBaseUrl(baseUrl);
        this.accessKey = accessKey == null ? "" : accessKey.trim();
        this.secretKey = secretKey == null ? "" : secretKey.trim();
        this.objectMapper = objectMapper;
        WebClient.Builder builder = webClientBuilder.clone();
        builder.codecs(configurer -> configurer.defaultCodecs()
                .maxInMemorySize(EXTERNAL_API_MAX_IN_MEMORY_BYTES));
        this.webClient = StringUtils.hasText(this.baseUrl)
                ? builder.baseUrl(this.baseUrl).build()
                : builder.build();
    }

    /**
     * 判断外部接口前缀是否已配置，未配置时调用方应进入降级或澄清分支。
     *
     * @return true 表示已配置外部接口前缀。
     */
    public boolean isConfigured() {
        return StringUtils.hasText(baseUrl) && StringUtils.hasText(accessKey) && StringUtils.hasText(secretKey);
    }

    /**
     * 按模板和项目类别查询办理指引候选；保留业务方 getTemaplateItemAll 的原拼写。
     */
    public Mono<com.fasterxml.jackson.databind.JsonNode> getHandlingGuideTemplateItems(
            String queryPath, String templateName, String projectCategory,
            Duration timeout, ExternalApiRequestContext context) {
        if (queryPath == null || !queryPath.matches("^/[A-Za-z0-9_/-]+$")
                || queryPath.startsWith("//") || queryPath.contains("..")) {
            return Mono.error(new IllegalArgumentException("办理指引查询路径必须为服务端配置的相对路径"));
        }
        return postJson(queryPath, Map.of("templateName", templateName, "projectCategory", projectCategory),
                timeout, context, com.fasterxml.jackson.databind.JsonNode.class);
    }

    /**
     * 查询当前可信操作人的办理指引创建权限，使用与创建接口相同的业务签名。
     */
    public Mono<com.fasterxml.jackson.databind.JsonNode> getHandlingGuidePermission(
            String permissionPath, Duration timeout, ExternalApiRequestContext context) {
        if (permissionPath == null || !permissionPath.matches("^/[A-Za-z0-9_/-]+$")
                || permissionPath.startsWith("//") || permissionPath.contains("..")) {
            return Mono.error(new IllegalArgumentException("办理指引权限路径必须为服务端配置的相对路径"));
        }
        if (context == null || !StringUtils.hasText(context.userId())) {
            return Mono.error(new IllegalArgumentException("查询办理指引创建权限时缺少当前用户"));
        }
        return getJson(permissionPath, "userId", context.userId(), timeout, context,
                com.fasterxml.jackson.databind.JsonNode.class);
    }

    /**
     * 办理指引表单的组织搜索，仅外发业务要求的 param。
     */
    public Mono<com.fasterxml.jackson.databind.JsonNode> searchHandlingGuideDepartments(
            String path, String param, Duration timeout, ExternalApiRequestContext context) {
        return postJson(path, Map.of("param", param), timeout, context, com.fasterxml.jackson.databind.JsonNode.class);
    }

    /**
     * 在选中组织及其子组织内按显示名称搜索联系人，分页参数保留业务协议类型。
     */
    public Mono<com.fasterxml.jackson.databind.JsonNode> searchHandlingGuideContacts(
            String path, String departmentIds, String displayName, int page, int size,
            Duration timeout, ExternalApiRequestContext context) {
        return postJson(path, Map.of("departmentIds", departmentIds, "deptRecursive", 1,
                        "displayName", displayName, "page", page, "size", size), timeout, context,
                com.fasterxml.jackson.databind.JsonNode.class);
    }

    /**
     * 新建办理指引；路径来自服务端配置，默认使用 /gims/rest/ 前缀并复用签名鉴权。
     */
    public Mono<com.fasterxml.jackson.databind.JsonNode> createHandlingGuide(
            String createPath,
            com.shenzhenenergy.newplatform.integration.gims.common.investment.HandlingGuideContracts.Payload request,
            Duration timeout, ExternalApiRequestContext context) {
        if (createPath == null || !createPath.matches("^/[A-Za-z0-9_/-]+$")
                || createPath.startsWith("//") || createPath.contains("..")) {
            return Mono.error(new IllegalArgumentException("办理指引创建路径必须为服务端配置的相对路径"));
        }
        ObjectNode body = request == null ? null : objectMapper.valueToTree(request);
        // templateItemId 由业务创建接口自行填充，旧页面传来的值也不能转发覆盖。
        if (body != null) {
            // 材料清单由独立的 createRelevantDocuments 接口负责，不能混入办理指引八字段请求。
            body.remove("billMaterials");
            for (String field : List.of("handlingGuideList", "handlingGuideSingleFusionList", "handlingGuidemultipleFusionList")) {
                body.path(field).forEach(row -> {
                    if (row instanceof ObjectNode item) item.remove("templateItemId");
                });
            }
            // 业务创建接口的联系电话字段原拼写为 phome；平台表单和草稿仍使用 phone。
            body.path("handlingGuideContactList").forEach(row -> {
                if (row instanceof ObjectNode item && item.has("phone")) {
                    item.set("phome", item.remove("phone"));
                }
            });
        }
        return postJson(createPath, body, timeout, context, com.fasterxml.jackson.databind.JsonNode.class);
    }

    /**
     * 新增材料清单；与办理指引创建共用签名和超时，但使用独立业务请求体。
     */
    public Mono<com.fasterxml.jackson.databind.JsonNode> createRelevantDocuments(
            String path,
            com.shenzhenenergy.newplatform.integration.gims.common.investment.HandlingGuideContracts.RelevantDocumentsRequest request,
            Duration timeout, ExternalApiRequestContext context) {
        if (path == null || !path.matches("^/[A-Za-z0-9_/-]+$")
                || path.startsWith("//") || path.contains("..")) {
            return Mono.error(new IllegalArgumentException("材料清单创建路径必须为服务端配置的相对路径"));
        }
        return postJson(path, request, timeout, context, com.fasterxml.jackson.databind.JsonNode.class);
    }

    /**
     * 调用境外项目资金汇总接口，项目编码只能来自已确认工作流；未传年月时按服务端上月查询。
     *
     * @param projectId      已确认且已鉴权的项目编码。
     * @param year           查询年份，可为空。
     * @param month          查询月份，可为空。
     * @param requestTimeout 本次外部调用超时时间。
     * @param context        可信链路和用户上下文。
     * @return 指定年月的境外项目资金汇总响应。
     */
    public Mono<OverseasProjectFundsResponse> getOverseasProjectFunds(
            String projectId, Integer year, Integer month, Duration requestTimeout, ExternalApiRequestContext context) {
        if (!StringUtils.hasText(projectId)) {
            return Mono.error(new AgentPlatformException(
                    AgentPlatformErrorCode.VALIDATION_FAILED, "查询境外项目资金时项目编码不能为空"));
        }
        YearMonth period = resolveFundsPeriod(year, month);
        if (!isConfigured()) {
            return Mono.empty();
        }
        Duration timeout = normalizeTimeout(requestTimeout);
        ExternalApiRequestContext callContext = normalizeContext(context);
        return Mono.defer(() -> {
            WebClient.RequestHeadersSpec<?> requestSpec = webClient.get().uri(uriBuilder -> uriBuilder
                    .path(GET_OVERSEAS_PROJECT_FUNDS_ROUTE)
                    .queryParam("code", projectId.trim())
                    .queryParam("year", period.getYear())
                    .queryParam("month", period.getMonthValue())
                    .build()).accept(MediaType.APPLICATION_JSON);
            applyRequestHeaders(requestSpec, callContext);
            return requestSpec.retrieve().bodyToMono(OverseasProjectFundsResponse.class).timeout(timeout)
                    .doOnSubscribe(ignored -> log.info(
                            "调用境外项目资金汇总接口: projectId={}, year={}, month={}, timeout={}, traceId={}, requestId={}, runId={}",
                            projectId.trim(), period.getYear(), period.getMonthValue(), timeout, callContext.traceId(),
                            callContext.requestId(), callContext.runId()))
                    // 资金报表排障需要识别 code=200 但 summaryList 为空的响应，因此完整记录该接口业务返参。
                    .doOnNext(result -> log.info(
                            "境外项目资金汇总接口返回: projectId={}, year={}, month={}, traceId={}, requestId={}, runId={}, response={}",
                            projectId.trim(), period.getYear(), period.getMonthValue(), callContext.traceId(),
                            callContext.requestId(), callContext.runId(), toLogPayload(result)))
                    .doOnError(error -> logExternalError(GET_OVERSEAS_PROJECT_FUNDS_ROUTE, timeout, callContext, error));
        });
    }

    /**
     * 查询项目合同签署和支付总额。
     *
     * @param code           已确认且已鉴权的项目编码。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @return 合同签署和支付总额响应。
     */
    public Mono<GetContractTotalDataResponse> getContractTotalData(String code, Duration requestTimeout) {
        return getContractTotalData(code, requestTimeout, ExternalApiRequestContext.empty());
    }

    /**
     * 查询项目合同签署和支付总额，并透传当前 Agent 的可信调用链上下文。
     *
     * @param code           已确认且已鉴权的项目编码。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @param context        链路和用户上下文。
     * @return 合同签署和支付总额响应。
     */
    public Mono<GetContractTotalDataResponse> getContractTotalData(
            String code, Duration requestTimeout, ExternalApiRequestContext context) {
        String projectId = requireQueryParameter(code, "查询合同总额时项目编码不能为空");
        return getJson(GET_CONTRACT_TOTAL_DATA_ROUTE, Map.of("code", projectId), requestTimeout,
                context, GetContractTotalDataResponse.class);
    }

    /**
     * 按项目、科目和期间查询合同明细。
     *
     * @param code           已确认且已鉴权的项目编码。
     * @param subjCode       外部平台科目编码。
     * @param year           查询年份。
     * @param month          查询月份。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @return 合同明细响应。
     */
    public Mono<QueryContractDataNewResponse> queryContractDataNew(
            String code, String subjCode, String year, String month, Duration requestTimeout) {
        return queryContractDataNew(code, subjCode, year, month, requestTimeout, ExternalApiRequestContext.empty());
    }

    /**
     * 按项目、科目和期间查询合同明细，并透传当前 Agent 的可信调用链上下文。
     *
     * @param code           已确认且已鉴权的项目编码。
     * @param subjCode       外部平台科目编码。
     * @param year           查询年份。
     * @param month          查询月份。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @param context        链路和用户上下文。
     * @return 合同明细响应。
     */
    public Mono<QueryContractDataNewResponse> queryContractDataNew(
            String code,
            String subjCode,
            String year,
            String month,
            Duration requestTimeout,
            ExternalApiRequestContext context) {
        Map<String, String> queryParameters = new LinkedHashMap<>();
        queryParameters.put("code", requireQueryParameter(code, "查询合同明细时项目编码不能为空"));
        queryParameters.put("subjCode", requireQueryParameter(subjCode, "查询合同明细时科目编码不能为空"));
        queryParameters.put("year", requireQueryParameter(year, "查询合同明细时年份不能为空"));
        queryParameters.put("month", requireQueryParameter(month, "查询合同明细时月份不能为空"));
        return getJson(QUERY_CONTRACT_DATA_NEW_ROUTE, queryParameters, requestTimeout,
                context, QueryContractDataNewResponse.class)
                .map(this::summarizeQueryContractDataNew);
    }

    /**
     * 查询新版境外项目资金汇总，年月须由调用方明确传入以保持下游接口语义。
     *
     * @param code           已确认且已鉴权的项目编码。
     * @param year           查询年份。
     * @param month          查询月份。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @return 境外项目资金汇总响应。
     */
    public Mono<GetOverseasProjectFundsNewResponse> getOverseasProjectFundsNew(
            String code, String year, String month, Duration requestTimeout) {
        return getOverseasProjectFundsNew(code, year, month, requestTimeout, ExternalApiRequestContext.empty());
    }

    /**
     * 查询新版境外项目资金汇总，并透传当前 Agent 的可信调用链上下文。
     *
     * @param code           已确认且已鉴权的项目编码。
     * @param year           查询年份。
     * @param month          查询月份。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @param context        链路和用户上下文。
     * @return 境外项目资金汇总响应。
     */
    public Mono<GetOverseasProjectFundsNewResponse> getOverseasProjectFundsNew(
            String code,
            String year,
            String month,
            Duration requestTimeout,
            ExternalApiRequestContext context) {
        Map<String, String> queryParameters = new LinkedHashMap<>();
        queryParameters.put("code", requireQueryParameter(code, "查询新版境外项目资金时项目编码不能为空"));
        queryParameters.put("year", requireQueryParameter(year, "查询新版境外项目资金时年份不能为空"));
        queryParameters.put("month", requireQueryParameter(month, "查询新版境外项目资金时月份不能为空"));
        return getJson(GET_OVERSEAS_PROJECT_FUNDS_NEW_ROUTE, queryParameters, requestTimeout,
                context, GetOverseasProjectFundsNewResponse.class);
    }

    /**
     * 查询新版境外项目资金汇总，并合并合同签署及支付金额。
     * 两个只读下游接口并发调用，以缩短外部查询耗时；仅在双方均返回成功业务码时更新汇总金额。
     *
     * @param code           已确认且已鉴权的项目编码。
     * @param year           查询年份。
     * @param month          查询月份。
     * @param requestTimeout 单个下游调用的超时时间。
     * @return 已合并合同金额、项目支出总额和支出比例的新版资金汇总响应。
     */
    public Mono<GetOverseasProjectFundsNewResponse> getOverseasProjectFundsNewWithContractTotals(
            String code, String year, String month, Duration requestTimeout) {
        return getOverseasProjectFundsNewWithContractTotals(
                code, year, month, requestTimeout, ExternalApiRequestContext.empty());
    }

    /**
     * 查询新版境外项目资金汇总并合并合同金额，同时透传当前 Agent 的可信调用链上下文。
     *
     * @param code           已确认且已鉴权的项目编码。
     * @param year           查询年份。
     * @param month          查询月份。
     * @param requestTimeout 单个下游调用的超时时间。
     * @param context        链路和用户上下文。
     * @return 已合并合同金额、项目支出总额和支出比例的新版资金汇总响应。
     */
    public Mono<GetOverseasProjectFundsNewResponse> getOverseasProjectFundsNewWithContractTotals(
            String code,
            String year,
            String month,
            Duration requestTimeout,
            ExternalApiRequestContext context) {
        ExternalApiRequestContext callContext = normalizeContext(context);
        return Mono.zip(
                        getOverseasProjectFundsNew(code, year, month, requestTimeout, callContext),
                        getContractTotalData(code, requestTimeout, callContext))
                .map(result -> mergeContractTotals(code, result.getT1(), result.getT2(), callContext));
    }

    /**
     * 归一化资金查询月份，年月均未提供时默认上月，部分提供或范围越界直接拒绝。
     */
    private YearMonth resolveFundsPeriod(Integer year, Integer month) {
        if (year == null && month == null) {
            return YearMonth.now().minusMonths(1);
        }
        if (year == null || month == null || year < 1000 || year > 9999 || month < 1 || month > 12) {
            throw new AgentPlatformException(AgentPlatformErrorCode.VALIDATION_FAILED,
                    "资金查询 year 必须为四位年份且 month 必须在 1 到 12 之间");
        }
        return YearMonth.of(year, month);
    }

    /**
     * 调用项目科目明细接口，供受控 HTML 弹窗加载已点击科目的明细。
     */
    public Mono<ProjectDetailsTableResponse> getProjectDetailsTable(
            String projectId, String subjectCode, Duration requestTimeout, ExternalApiRequestContext context) {
        if (!isConfigured()) {
            return Mono.empty();
        }
        Duration timeout = normalizeTimeout(requestTimeout);
        ExternalApiRequestContext callContext = normalizeContext(context);
        return Mono.defer(() -> {
            WebClient.RequestHeadersSpec<?> requestSpec = webClient.get().uri(uriBuilder -> uriBuilder
                    .path(GET_PROJECT_DETAILS_TABLE_ROUTE).queryParam("code", projectId)
                    .queryParam("subjCode", subjectCode).build()).accept(MediaType.APPLICATION_JSON);
            applyRequestHeaders(requestSpec, callContext);
            return requestSpec.retrieve().bodyToMono(ProjectDetailsTableResponse.class).timeout(timeout)
                    .doOnNext(result -> logExternalResponse(GET_PROJECT_DETAILS_TABLE_ROUTE, callContext, result))
                    .doOnError(error -> logExternalError(GET_PROJECT_DETAILS_TABLE_ROUTE, timeout, callContext, error));
        });
    }

    /**
     * 使用资金汇总接口为具体科目返回的明细 URL 查询数据，URL 及其查询参数均由已冻结快照提供。
     *
     * @param detailUrl      getOverseasProjectFunds 返回的科目明细 URL。
     * @param requestTimeout 外部调用超时。
     * @param context        可信链路与用户上下文。
     * @return 外部平台返回的项目科目明细。
     */
    public Mono<ProjectDetailsTableResponse> getProjectDetailsTableByFundsUrl(
            String detailUrl, Duration requestTimeout, ExternalApiRequestContext context) {
        if (!isConfigured()) {
            return Mono.empty();
        }
        URI target = fundsDetailUri(detailUrl);
        Duration timeout = normalizeTimeout(requestTimeout);
        ExternalApiRequestContext callContext = normalizeContext(context);
        return Mono.defer(() -> {
            WebClient.RequestHeadersSpec<?> requestSpec = webClient.get().uri(target).accept(MediaType.APPLICATION_JSON);
            applyRequestHeaders(requestSpec, callContext);
            return requestSpec.retrieve().bodyToMono(ProjectDetailsTableResponse.class).timeout(timeout)
                    .doOnSubscribe(ignored -> log.info(
                            "调用资金汇总返回的科目明细接口: path={}, traceId={}, requestId={}, runId={}",
                            target.getRawPath(), callContext.traceId(), callContext.requestId(), callContext.runId()))
                    .doOnNext(result -> logExternalResponse(target.getRawPath(), callContext, result))
                    .doOnError(error -> logExternalError(target.getRawPath(), timeout, callContext, error));
        });
    }

    /**
     * 查询项目主数据，按平台统一的项目编码补齐业务板块等字段。
     *
     * @param projectId      用户已选择并鉴权的项目编码。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @return 查询到的项目详细信息。
     */
    public Mono<InitialResearchResStructure> queryProjectMasterData(String projectId,
                                                                    Duration requestTimeout) {
        if (!StringUtils.hasText(projectId)) {
            return Mono.empty();
        }
        ProjectInfoParamStructure request = new ProjectInfoParamStructure();
        request.code = projectId;
        return getProjectInof(request, requestTimeout);
    }

    /**
     * 调用投资发展平台查询项目详细信息接口。
     *
     * @param request        项目编码查询请求体。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @return 项目详细信息结构化响应。
     */
    public Mono<InitialResearchResStructure> getProjectInof(ProjectInfoParamStructure request,
                                                            Duration requestTimeout) {
        return getProjectInof(request, requestTimeout, ExternalApiRequestContext.empty());
    }

    /**
     * 调用项目详细信息接口并透传当前 Agent 的租户、用户和链路上下文。
     *
     * @param request        项目编码查询请求体。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @param context        可信调用链上下文。
     * @return 项目详细信息结构化响应。
     */
    public Mono<InitialResearchResStructure> getProjectInof(ProjectInfoParamStructure request,
                                                            Duration requestTimeout,
                                                            ExternalApiRequestContext context) {
        return postJson(GET_PROJECT_INOF_ROUTE, request, requestTimeout,
                context, InitialResearchResStructure.class);
    }

    /**
     * 调用投资发展平台项目信息创建或修改接口。
     *
     * @param request        项目信息创建或修改请求体。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @return 项目信息创建或修改响应，result 已解析为业务对象。
     */
    public Mono<CreateAndPutProjectInformationResponse> createAndPutProjectInformation(
            InitialResearchParamStructure request,
            Duration requestTimeout) {
        return createAndPutProjectInformation(request, requestTimeout, ExternalApiRequestContext.empty());
    }

    /**
     * 调用项目信息创建或修改接口，并透传确认保存链路上下文。
     *
     * @param request        项目信息创建或修改请求体。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @param context        链路和用户上下文。
     * @return 项目信息创建或修改响应。
     */
    public Mono<CreateAndPutProjectInformationResponse> createAndPutProjectInformation(
            InitialResearchParamStructure request,
            Duration requestTimeout,
            ExternalApiRequestContext context) {
        return postJson(CREATE_AND_PUT_PROJECT_INFORMATION_ROUTE, request, requestTimeout,
                context, ResponseBodyStructure.class)
                .map(this::toCreateAndPutProjectInformationResponse);
    }

    /**
     * 调用投资发展平台获取用户名下项目编码接口。
     *
     * @param request        用户权限查询请求体。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @return 用户名下项目编码响应，result 已解析为项目编码列表。
     */
    public Mono<GetPermissionLogicResponse> getPermissionLogic(PermissionLogicParamStructure request,
                                                               Duration requestTimeout) {
        return postJson(GET_PERMISSION_LOGIC_ROUTE, request, requestTimeout, ResponseBodyStructure.class)
                .map(this::toGetPermissionLogicResponse);
    }

    /**
     * 按 IAM 用户唯一标识查询用户信息。
     *
     * @param userId         IAM 用户唯一标识，对应下游 userId 查询参数。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @return 包含用户信息的下游业务响应。
     */
    public Mono<GetUserIamResponse> getUserIam(String userId, Duration requestTimeout) {
        return getUserIam(userId, requestTimeout, ExternalApiRequestContext.empty());
    }

    /**
     * 按 IAM 用户唯一标识查询用户信息，并透传当前 Agent 的可信调用链上下文。
     *
     * @param userId         IAM 用户唯一标识，对应下游 userId 查询参数。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @param context        链路和用户上下文。
     * @return 包含用户信息的下游业务响应。
     */
    public Mono<GetUserIamResponse> getUserIam(
            String userId,
            Duration requestTimeout,
            ExternalApiRequestContext context) {
        return getJson(GET_USER_IAM_ROUTE, "userId",
                requireQueryParameter(userId, "查询 IAM 用户信息时 userId 不能为空"),
                requestTimeout, context, GetUserIamResponse.class);
    }

    /**
     * 调用用户管理平台查询部门信息接口；传入空请求对象时查询全部部门。
     *
     * @param request        部门筛选请求体。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @return 匹配的部门信息列表。
     */
    public Mono<List<DepartmentInfoVoUsermanageImportStructure>> queryDepartment(
            QueryDepartmentBodyUsermanageImportStructure request,
            Duration requestTimeout) {
        return queryDepartment(request, requestTimeout, ExternalApiRequestContext.empty());
    }

    /**
     * 调用用户管理平台查询部门信息接口，并透传文件回填链路上下文。
     *
     * @param request        部门筛选请求体。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @param context        链路和用户上下文。
     * @return 匹配的部门信息列表。
     */
    public Mono<List<DepartmentInfoVoUsermanageImportStructure>> queryDepartment(
            QueryDepartmentBodyUsermanageImportStructure request,
            Duration requestTimeout,
            ExternalApiRequestContext context) {
        return postJson(QUERY_DEPARTMENT_ROUTE, request, requestTimeout,
                context,
                new ParameterizedTypeReference<>() {
                });
    }

    /**
     * 调用用户管理平台按部门分页查询人员接口。
     *
     * @param request        部门与用户筛选、分页请求体。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @return 包含用户列表与分页元数据的响应。
     */
    public Mono<ApiReturnOfSelectPageQueryUsermanageImportStructure> selectPageQuery(
            SelectPageQueryBodyUsermanageImportStructure request,
            Duration requestTimeout) {
        return selectPageQuery(request, requestTimeout, ExternalApiRequestContext.empty());
    }

    /**
     * 调用用户管理平台分页查询人员接口，并透传文件回填链路上下文。
     *
     * @param request        人员筛选与分页请求体。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @param context        链路和用户上下文。
     * @return 包含用户列表与分页元数据的响应。
     */
    public Mono<ApiReturnOfSelectPageQueryUsermanageImportStructure> selectPageQuery(
            SelectPageQueryBodyUsermanageImportStructure request,
            Duration requestTimeout,
            ExternalApiRequestContext context) {
        return postJson(SELECT_PAGE_QUERY_ROUTE, request, requestTimeout,
                context, ApiReturnOfSelectPageQueryUsermanageImportStructure.class);
    }

    /**
     * 调用投资发展平台根据开发单位编码生成完整新项目编码接口。
     *
     * @param request        开发单位编码请求体。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @return 包含完整新项目编码的外部响应。
     */
    public Mono<GetSerialNobyCodeResponse> getSerialNobyCode(GetSerialNobyCodeRequest request,
                                                             Duration requestTimeout) {
        return postJson(GET_SERIAL_NO_BY_CODE_ROUTE, request, requestTimeout,
                GetSerialNobyCodeResponse.class);
    }

    /**
     * 查询国外项目编码和名称，传入项目编码集合时查询匹配项目。
     *
     * @param codes          可选项目编码集合，为空时查询全部项目。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @return 外部平台项目编码和项目名称响应。
     */
    public Mono<GetProjectCodeAndNameResponse> getProjectCodeAll(List<String> codes,
                                                                 Duration requestTimeout) {
        return getProjectCodeAll(codes, requestTimeout, ExternalApiRequestContext.empty());
    }

    /**
     * 按项目类型查询项目编码和名称，使用空链路上下文。
     */
    public Mono<GetProjectCodeAndNameResponse> getProjectCodeAll(
            List<String> codes, Integer type, Duration requestTimeout) {
        return getProjectCodeAll(codes, type, requestTimeout, ExternalApiRequestContext.empty());
    }

    /**
     * 查询国外项目编码和名称，并透传当前 Agent 的租户、用户和链路上下文。
     *
     * @param codes          可选项目编码集合，为空时查询全部项目。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @param context        可信调用链上下文。
     * @return 外部平台项目编码和项目名称响应。
     */
    public Mono<GetProjectCodeAndNameResponse> getProjectCodeAll(
            List<String> codes,
            Duration requestTimeout,
            ExternalApiRequestContext context) {
        return getProjectCodeAll(codes, null, requestTimeout, context);
    }

    /**
     * 按项目类型查询项目编码和名称，兼容未指定类型的既有查询。
     *
     * @param codes          可选项目编码集合，为空时查询指定类型的全部项目。
     * @param type           可选项目类型，暂定 0 国内、1 国外；为空时默认国外。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @param context        可信调用链上下文。
     * @return 外部平台项目编码和项目名称响应。
     */
    public Mono<GetProjectCodeAndNameResponse> getProjectCodeAll(
            List<String> codes,
            Integer type,
            Duration requestTimeout,
            ExternalApiRequestContext context) {
        // GIMS 全量查询要求显式传入 code=，省略参数与空值的接口语义不同。
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("code", Optional.ofNullable(joinCodes(codes)).orElse(""));
        // 既有调用查询的是国外项目，升级后显式传 1，避免依赖下游默认值。
        parameters.put("type", type == null ? "1" : type.toString());
        return getJson(GET_PROJECT_CODE_ALL_ROUTE, parameters, requestTimeout,
                context, GetProjectCodeAndNameResponse.class);
    }

    /**
     * 按单个项目编码及可选阶段查询各业务节点的附件集合。
     *
     * @param request        单个项目编码及可选附件阶段请求体。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @return 包含业务节点名称、附件路径和更新时间的响应。
     */
    public Mono<GetAttachmentCollectionResponse> getAttachmentCollection(
            GetAttachmentCollectionRequest request,
            Duration requestTimeout) {
        return getAttachmentCollection(request, requestTimeout, ExternalApiRequestContext.empty());
    }

    /**
     * 按单个项目编码及可选阶段查询附件集合，并透传租户、用户和链路上下文。
     *
     * @param request        单个项目编码及可选附件阶段请求体。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @param context        可信调用链上下文。
     * @return 包含业务节点名称、附件路径和更新时间的响应。
     */
    public Mono<GetAttachmentCollectionResponse> getAttachmentCollection(
            GetAttachmentCollectionRequest request,
            Duration requestTimeout,
            ExternalApiRequestContext context) {
        // 全阶段查询必须显式发送 JSON null，避免字段被序列化配置省略后改变下游语义。
        ObjectNode body = request == null ? null : objectMapper.valueToTree(request);
        if (body != null && request.type == null) {
            body.putNull("type");
        }
        return postJson(GET_ATTACHMENT_COLLECTION_ROUTE, body, requestTimeout,
                context, GetAttachmentCollectionResponse.class);
    }

    /**
     * 分页查询海外项目基本信息。
     *
     * @param request        项目编码筛选与分页请求体。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @return 包含项目初期研判信息的分页响应。
     */
    public Mono<GetOvBasicInformationResponse> getOvBasicInformation(
            GetOvBasicInformationRequest request,
            Duration requestTimeout) {
        return getOvBasicInformation(request, requestTimeout, ExternalApiRequestContext.empty());
    }

    /**
     * 分页查询海外项目基本信息，并透传当前 Agent 的可信调用链上下文。
     *
     * @param request        项目编码筛选与分页请求体。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @param context        链路和用户上下文。
     * @return 包含项目初期研判信息的分页响应。
     */
    public Mono<GetOvBasicInformationResponse> getOvBasicInformation(
            GetOvBasicInformationRequest request,
            Duration requestTimeout,
            ExternalApiRequestContext context) {
        return postJson(GET_OV_BASIC_INFORMATION_ROUTE, request, requestTimeout,
                context, GetOvBasicInformationResponse.class);
    }

    /**
     * 按一个或多个逗号分隔的项目编码查询海外项目股东信息。
     *
     * @param codes          项目编码集合。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @return 股东信息响应。
     */
    public Mono<GetOvProjectInfoShareholdersResponse> getOvProjectInfoShareholders(
            List<String> codes,
            Duration requestTimeout) {
        return getOvProjectInfoShareholders(codes, requestTimeout, ExternalApiRequestContext.empty());
    }

    /**
     * 按一个或多个项目编码查询海外项目股东信息，并透传当前 Agent 的可信调用链上下文。
     *
     * @param codes          项目编码集合。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @param context        链路和用户上下文。
     * @return 股东信息响应。
     */
    public Mono<GetOvProjectInfoShareholdersResponse> getOvProjectInfoShareholders(
            List<String> codes,
            Duration requestTimeout,
            ExternalApiRequestContext context) {
        String code = joinCodes(codes);
        if (!StringUtils.hasText(code)) {
            return Mono.error(new AgentPlatformException(
                    AgentPlatformErrorCode.VALIDATION_FAILED,
                    "查询海外项目股东信息时项目编码不能为空"));
        }
        return getJson(GET_OV_PROJECT_INFO_SHAREHOLDERS_ROUTE, "code", code, requestTimeout,
                context, GetOvProjectInfoShareholdersResponse.class);
    }

    /**
     * 根据项目编码查询当前项目阶段。
     *
     * @param code           用户已选择并鉴权的项目编码。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @return 项目当前阶段响应。
     */
    public Mono<GetProjectPhaseResponse> getProjectPhase(String code, Duration requestTimeout) {
        return getProjectPhase(code, requestTimeout, ExternalApiRequestContext.empty());
    }

    /**
     * 根据项目编码查询当前项目阶段，并透传当前 Agent 的可信调用链上下文。
     *
     * @param code           用户已选择并鉴权的项目编码。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @param context        链路和用户上下文。
     * @return 项目当前阶段响应。
     */
    public Mono<GetProjectPhaseResponse> getProjectPhase(
            String code,
            Duration requestTimeout,
            ExternalApiRequestContext context) {
        if (!StringUtils.hasText(code)) {
            return Mono.error(new AgentPlatformException(
                    AgentPlatformErrorCode.VALIDATION_FAILED,
                    "查询项目当前阶段时项目编码不能为空"));
        }
        return getJson(GET_PROJECT_PHASE_ROUTE, "code", code, requestTimeout,
                context, GetProjectPhaseResponse.class);
    }

    /**
     * 根据项目编码查询各项目阶段进展。
     *
     * @param code           用户已选择并鉴权的项目编码。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @return 项目各阶段进展响应。
     */
    public Mono<GetOvProjectProgressResponse> getOvProjectProgress(String code, Duration requestTimeout) {
        return getOvProjectProgress(code, requestTimeout, ExternalApiRequestContext.empty());
    }

    /**
     * 根据项目编码查询各项目阶段进展，并透传当前 Agent 的可信调用链上下文。
     *
     * @param code           用户已选择并鉴权的项目编码。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @param context        链路和用户上下文。
     * @return 项目各阶段进展响应。
     */
    public Mono<GetOvProjectProgressResponse> getOvProjectProgress(
            String code,
            Duration requestTimeout,
            ExternalApiRequestContext context) {
        if (!StringUtils.hasText(code)) {
            return Mono.error(new AgentPlatformException(
                    AgentPlatformErrorCode.VALIDATION_FAILED,
                    "查询项目各阶段进展时项目编码不能为空"));
        }
        return getJson(GET_OV_PROJECT_PROGRESS_ROUTE, "code", code, requestTimeout,
                context, GetOvProjectProgressResponse.class);
    }

    /**
     * 查询项目模板配置项数据。
     *
     * @param request        项目编码、项目阶段和工作内容查询条件。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @return 项目模板配置项数据响应。
     */
    public Mono<GetTemplateConfigurationResponse> getTemplateConfiguration(
            GetTemplateConfigurationRequest request,
            Duration requestTimeout) {
        return getTemplateConfiguration(request, requestTimeout, ExternalApiRequestContext.empty());
    }

    /**
     * 查询项目模板配置项数据，并透传当前 Agent 的可信调用链上下文。
     *
     * @param request        项目编码、项目阶段和工作内容查询条件。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @param context        链路和用户上下文。
     * @return 项目模板配置项数据响应。
     */
    public Mono<GetTemplateConfigurationResponse> getTemplateConfiguration(
            GetTemplateConfigurationRequest request,
            Duration requestTimeout,
            ExternalApiRequestContext context) {
        if (request == null || !StringUtils.hasText(request.code)
                || !StringUtils.hasText(request.projectStageName)
                || !StringUtils.hasText(request.workContent)) {
            return Mono.error(new AgentPlatformException(
                    AgentPlatformErrorCode.VALIDATION_FAILED,
                    "查询项目模板配置项时项目编码、项目阶段和工作内容不能为空"));
        }
        //项目信息  ----  初期研判
        //投资备案  ----  建前准备
        //todo 临时转化
        if ("项目信息".equals(request.projectStageName)) {
            request.projectStageName = "初期研判";
        }
        if ("投资备案".equals(request.projectStageName)) {
            request.projectStageName = "建前准备";
        }
        return postJson(GET_TEMPLATE_CONFIGURATION_ROUTE, request, requestTimeout,
                context, GetTemplateConfigurationResponse.class);
    }

    /**
     * 按知识库分类所属领域编码查询文档。
     *
     * @param type           文档分类，仅支持 {@code POLICY_DOCUMENT}（监管与政策文件）、
     *                       {@code ANALYSIS_MATERIAL}（项目分析资料）、
     *                       {@code INSTITUTIONAL_DOCUMENT}（制度文件）。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @return 匹配的知识库文档列表，合法空数组保持为空列表。
     */
    public Mono<List<PubKmFileEntity>> getLoadDocData(String type, Duration requestTimeout) {
        return getLoadDocData(type, requestTimeout, ExternalApiRequestContext.empty());
    }

    /**
     * 查询知识库文档，并透传当前 Agent 的可信调用链上下文。
     *
     * @param type           文档分类，仅支持 {@code POLICY_DOCUMENT}（监管与政策文件）、
     *                       {@code ANALYSIS_MATERIAL}（项目分析资料）、
     *                       {@code INSTITUTIONAL_DOCUMENT}（制度文件）。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @param context        链路和用户上下文。
     * @return 匹配的知识库文档列表，下游故障以平台错误码返回。
     */
    public Mono<List<PubKmFileEntity>> getLoadDocData(
            String type,
            Duration requestTimeout,
            ExternalApiRequestContext context) {
        if (type == null) {
            return Mono.error(new AgentPlatformException(
                    AgentPlatformErrorCode.VALIDATION_FAILED, "查询知识库文档时必须传入 type"));
        }
        if (!isConfigured()) {
            return Mono.error(new AgentPlatformException(
                    AgentPlatformErrorCode.DEPENDENCY_NOT_CONFIGURED, "知识库文档查询的外部接口地址或凭证未配置"));
        }
        Duration timeout = normalizeTimeout(requestTimeout);
        ExternalApiRequestContext callContext = normalizeContext(context);
        return Mono.defer(() -> {
            long startedAt = System.nanoTime();
            // URI 构造和认证纳入响应式错误链，参数作为 URI 变量编码，保留空值、+ 和花括号等原始内容。
            return Mono.defer(() -> {
                        WebClient.RequestHeadersSpec<?> requestSpec = webClient.get()
                                .uri(uriBuilder -> uriBuilder.path(GET_LOAD_DOC_DATA_ROUTE)
                                        .queryParam("type", "{type}").build(Map.of("type", type)))
                                .accept(MediaType.APPLICATION_JSON);
                        applyRequestHeaders(requestSpec, callContext);
                        // 源接口直接返回数组，沿用公共实体解码，不添加未经证实的响应包装。
                        return requestSpec.retrieve().bodyToMono(PubKmFileEntity[].class).map(Arrays::asList);
                    }).timeout(timeout)
                    .switchIfEmpty(Mono.error(new AgentPlatformException(
                            AgentPlatformErrorCode.DOWNSTREAM_UNAVAILABLE, "知识库文档查询未返回 JSON 数组",
                            callContext.traceId(), callContext.requestId(), callContext.runId(),
                            Map.of("path", GET_LOAD_DOC_DATA_ROUTE))))
                    .onErrorMap(error -> {
                        if (error instanceof AgentPlatformException) {
                            return error;
                        }
                        AgentPlatformErrorCode code = error instanceof TimeoutException
                                ? AgentPlatformErrorCode.TIMEOUT : AgentPlatformErrorCode.DOWNSTREAM_UNAVAILABLE;
                        if (error instanceof WebClientResponseException responseError) {
                            code = switch (responseError.getStatusCode().value()) {
                                case 400, 422 -> AgentPlatformErrorCode.VALIDATION_FAILED;
                                case 401, 403 -> AgentPlatformErrorCode.PERMISSION_DENIED;
                                case 408, 504 -> AgentPlatformErrorCode.TIMEOUT;
                                case 429 -> AgentPlatformErrorCode.RATE_LIMITED;
                                default -> AgentPlatformErrorCode.DOWNSTREAM_UNAVAILABLE;
                            };
                        }
                        var failure = new AgentPlatformException(code, "知识库文档查询失败",
                                callContext.traceId(), callContext.requestId(), callContext.runId(),
                                Map.of("path", GET_LOAD_DOC_DATA_ROUTE));
                        failure.initCause(error);
                        return failure;
                    })
                    .doOnSubscribe(ignored -> log.info(
                            "调用知识库文档接口: method=GET, path={}, type={}, timeout={}, traceId={}, requestId={}, runId={}",
                            GET_LOAD_DOC_DATA_ROUTE, type, timeout, callContext.traceId(), callContext.requestId(), callContext.runId()))
                    .doOnNext(files -> log.info(
                            "知识库文档接口返回: method=GET, path={}, type={}, response={}, elapsedMs={}, traceId={}, requestId={}, runId={}",
                            GET_LOAD_DOC_DATA_ROUTE, type, toLogPayload(files), elapsedMillis(startedAt),
                            callContext.traceId(), callContext.requestId(), callContext.runId()))
                    // 先转换平台错误再记录，确保 GET 方法、错误码和调用方收到的失败一致，保留原始异常栈。
                    .doOnError(AgentPlatformException.class, error -> {
                        Throwable original = error.getCause() == null ? error : error.getCause();
                        log.error(
                                "知识库文档查询失败: method=GET, path={}, type={}, timeout={}, elapsedMs={}, traceId={}, requestId={}, runId={}, errorCode={}, errorType={}, reason={}",
                                GET_LOAD_DOC_DATA_ROUTE, type, timeout, elapsedMillis(startedAt),
                                callContext.traceId(), callContext.requestId(), callContext.runId(),
                                error.errorCode(), original.getClass().getName(), original.getMessage(), error);
                    });
        });
    }

    /**
     * 下载知识文档返参中的 fileUrl，复用已有 GIMS 附件路径校验和流式下载。
     *
     * @param fileUrl        业务系统返回的同 GIMS 主机绝对 URL 或附件相对路径。
     * @param requestTimeout 本次文件下载超时时间。
     * @param context        可信调用链上下文。
     * @return 原始附件字节流，中文路径和查询参数保持原值。
     */
    public Flux<DataBuffer> downloadKnowledgeDocument(
            String fileUrl, Duration requestTimeout, ExternalApiRequestContext context) {
        return Flux.defer(() -> {
            if (!isConfigured()) {
                return Flux.error(new AgentPlatformException(
                        AgentPlatformErrorCode.DEPENDENCY_NOT_CONFIGURED, "知识附件下载的外部接口未配置"));
            }
            return downloadAttachmentFromUri(
                    knowledgeDocumentDownloadUri(fileUrl), fileUrl, requestTimeout, context);
        });
    }

    /**
     * 使用可选 ETag 条件请求下载知识附件，正文直接流式写入调用方管理的临时文件。
     *
     * @param fileUrl        业务系统返回的同 GIMS 主机绝对 URL 或附件相对路径。
     * @param etag           上次下载返回的 ETag，非空时发送 If-None-Match。
     * @param target         调用方已分配的目标文件，失败和取消后的清理由调用方负责。
     * @param requestTimeout 本次请求和正文写入的超时时间。
     * @param context        可信调用链上下文。
     * @return 200 正文写入完成或 304 未变化的结果，以及本次可使用的 ETag。
     */
    public Mono<KnowledgeDocumentDownloadResult> downloadKnowledgeDocumentToFile(
            String fileUrl, String etag, Path target, Duration requestTimeout, ExternalApiRequestContext context) {
        Duration timeout = normalizeTimeout(requestTimeout);
        ExternalApiRequestContext callContext = normalizeContext(context);
        boolean conditionalRequest = StringUtils.hasText(etag);
        return Mono.defer(() -> {
            long startedAt = System.nanoTime();
            return Mono.defer(() -> {
                        if (!isConfigured()) {
                            return Mono.error(new AgentPlatformException(
                                    AgentPlatformErrorCode.DEPENDENCY_NOT_CONFIGURED, "知识附件下载的外部接口未配置"));
                        }
                        URI downloadUri = knowledgeDocumentDownloadUri(fileUrl);
                        WebClient.RequestHeadersSpec<?> requestSpec = webClient.get().uri(downloadUri).accept(MediaType.ALL);
                        applyRequestHeaders(requestSpec, callContext);
                        if (conditionalRequest) {
                            requestSpec.header(HttpHeaders.IF_NONE_MATCH, etag);
                        }
                        return requestSpec.exchangeToMono(response -> {
                            int status = response.statusCode().value();
                            String responseEtag = response.headers().asHttpHeaders().getETag();
                            if (status == 200) {
                                // 必须在 exchangeToMono 内消费完正文，避免回调提前结束后 WebClient 释放响应体。
                                return DataBufferUtils.write(response.bodyToFlux(DataBuffer.class), target)
                                        .thenReturn(new KnowledgeDocumentDownloadResult(false, responseEtag));
                            }
                            if (status == 304 && conditionalRequest) {
                                // 仅真实发送过条件头的请求可复用旧正文；200 未带 ETag 时不能沿用旧验证值。
                                return response.releaseBody().thenReturn(new KnowledgeDocumentDownloadResult(
                                        true, responseEtag == null ? etag : responseEtag));
                            }
                            // 204、206、重定向和错误响应均不得写成附件，保留原 HTTP 状态供标准错误映射使用。
                            return response.createException()
                                    .flatMap(error -> Mono.<KnowledgeDocumentDownloadResult>error(error));
                        });
                    }).timeout(timeout)
                    .onErrorMap(error -> {
                        if (error instanceof AgentPlatformException) {
                            return error;
                        }
                        AgentPlatformErrorCode code = error instanceof TimeoutException
                                ? AgentPlatformErrorCode.TIMEOUT : AgentPlatformErrorCode.DOWNSTREAM_UNAVAILABLE;
                        if (error instanceof WebClientResponseException responseError) {
                            code = switch (responseError.getStatusCode().value()) {
                                case 400, 422 -> AgentPlatformErrorCode.VALIDATION_FAILED;
                                case 401, 403 -> AgentPlatformErrorCode.PERMISSION_DENIED;
                                case 408, 504 -> AgentPlatformErrorCode.TIMEOUT;
                                case 429 -> AgentPlatformErrorCode.RATE_LIMITED;
                                default -> AgentPlatformErrorCode.DOWNSTREAM_UNAVAILABLE;
                            };
                        }
                        var failure = new AgentPlatformException(code, "知识附件下载失败",
                                callContext.traceId(), callContext.requestId(), callContext.runId(),
                                Map.of("path", "/gims/upload/"));
                        failure.initCause(error);
                        return failure;
                    })
                    .doOnSubscribe(ignored -> log.info(
                            "知识附件下载请求开始: method=GET, path=/gims/upload/, conditional={}, timeout={}, traceId={}, requestId={}, runId={}",
                            conditionalRequest, timeout, callContext.traceId(), callContext.requestId(), callContext.runId()))
                    .doOnNext(result -> log.info(
                            "知识附件下载响应完成: method=GET, path=/gims/upload/, notModified={}, etagPresent={}, elapsedMs={}, traceId={}, requestId={}, runId={}",
                            result.notModified(), StringUtils.hasText(result.etag()), elapsedMillis(startedAt),
                            callContext.traceId(), callContext.requestId(), callContext.runId()))
                    .doOnError(AgentPlatformException.class, error -> {
                        Throwable original = error.getCause() == null ? error : error.getCause();
                        log.error(
                                "知识附件下载失败: method=GET, path=/gims/upload/, conditional={}, timeout={}, elapsedMs={}, traceId={}, requestId={}, runId={}, errorCode={}, errorType={}, reason={}",
                                conditionalRequest, timeout, elapsedMillis(startedAt),
                                callContext.traceId(), callContext.requestId(), callContext.runId(),
                                error.errorCode(), original.getClass().getName(), original.getMessage(), error);
                    });
        });
    }

    /**
     * 知识附件条件下载结果；200 响应没有 ETag 时返回空值，避免复用失效的旧验证值。
     *
     * @param notModified true 表示收到合法 304，目标文件未写入正文。
     * @param etag        本次响应的 ETag；304 缺失时保留请求值，200 缺失时为 null。
     */
    public record KnowledgeDocumentDownloadResult(boolean notModified, String etag) {
    }

    /**
     * 保留知识附件原查询串的编码与参数顺序，同时复用已有同源和 /gims/upload/ 路径边界。
     */
    private URI knowledgeDocumentDownloadUri(String fileUrl) {
        try {
            UriComponents source = UriComponentsBuilder.fromUriString(fileUrl).build();
            URI configured = URI.create(baseUrl);
            if (source.getFragment() != null || source.getHost() != null
                    && (!configured.getHost().equalsIgnoreCase(source.getHost())
                    || !configured.getScheme().equalsIgnoreCase(source.getScheme())
                    || effectivePort(configured.getPort(), configured.getScheme())
                    != effectivePort(source.getPort(), source.getScheme()))) {
                throw invalidAttachmentPath();
            }
            String path = source.getPath();
            if (path != null && path.startsWith("/gims/upload/")) {
                path = path.substring("/gims".length());
            }
            URI downloadUri = attachmentDownloadUri(path);
            int queryStart = fileUrl.indexOf('?');
            if (queryStart < 0) {
                return downloadUri;
            }
            String query = fileUrl.substring(queryStart + 1);
            // 先将中文编码为 ASCII 再解码校验，避免 Spring 对混合原始中文和百分号转义截取字符低字节。
            // 保留原百分号转义、字面 + 及参数顺序；非法转义仍由 decode 拒绝，编码控制字符仍会被检出。
            String encodedQuery = UriUtils.encodeQuery(query, StandardCharsets.UTF_8).replace("%25", "%");
            if (containsControl(UriUtils.decode(encodedQuery, StandardCharsets.UTF_8))) {
                throw invalidAttachmentPath();
            }
            return URI.create(downloadUri.toASCIIString() + "?" + encodedQuery);
        } catch (RuntimeException exception) {
            if (exception instanceof AgentPlatformException platformException) {
                throw platformException;
            }
            throw invalidAttachmentPath();
        }
    }

    /**
     * URL 未显式写端口时按协议默认值比较，保留既有同源附件下载边界。
     */
    private int effectivePort(int port, String scheme) {
        return port >= 0 ? port : "https".equalsIgnoreCase(scheme) ? 443 : 80;
    }

    /**
     * 查询全部海外全生命周期业务区块的字段中文解释。
     *
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @return 全部业务区块的字段编码与中文解释。
     */
    public Mono<GetParameterKeyValueResponse> getParameterKeyValue(Duration requestTimeout) {
        return getParameterKeyValue(null, requestTimeout, ExternalApiRequestContext.empty());
    }

    /**
     * 按业务区块查询字段中文解释。
     *
     * @param type           业务区块类型：0 项目基本信息及股东方、1 项目立项甘特图、2 前期工作、3 建前准备。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @return 对应业务区块的字段编码与中文解释。
     */
    public Mono<GetParameterKeyValueResponse> getParameterKeyValue(String type, Duration requestTimeout) {
        return getParameterKeyValue(type, requestTimeout, ExternalApiRequestContext.empty());
    }

    /**
     * 按业务区块查询字段中文解释，并透传当前 Agent 的可信调用链上下文。
     * 空 type 会作为空查询参数发送，使外部服务进入其全部业务区块返回分支。
     * <p>
     * type：
     * 0：表示项目基本信息 && 股东方数据信息
     * 1： 表示项目立项-甘特图数据
     * 2：表示前期工作
     * 3：表示建前准备
     * 4：表示项目阶段
     * 不传递：查询全部
     *
     * @param type           业务区块类型，可为空以查询全部。
     * @param requestTimeout 本次 HTTP 调用超时时间。
     * @param context        链路和用户上下文。
     * @return 对应业务区块或全部业务区块的字段编码与中文解释。
     */
    public Mono<GetParameterKeyValueResponse> getParameterKeyValue(
            String type,
            Duration requestTimeout,
            ExternalApiRequestContext context) {
        String normalizedType = blankToNull(type);
        if (normalizedType != null && !List.of("0", "1", "2", "3", "4").contains(normalizedType)) {
            return Mono.error(new AgentPlatformException(
                    AgentPlatformErrorCode.VALIDATION_FAILED,
                    "字段中文解释查询 type 仅支持 0、1、2、3 或空值"));
        }
        return getJsonIncludingEmptyValue(GET_PARAMETER_KEY_VALUE_ROUTE, "type", normalizedType,
                requestTimeout, context, GetParameterKeyValueResponse.class);
    }

    /**
     * 下载附件集合接口返回的文件路径，并以响应式字节流返回。
     *
     * @param attachmentPath 附件集合中的 /upload/ 相对路径。
     * @param requestTimeout 本次文件下载超时时间。
     * @return 不聚合到内存的附件字节流。
     */
    public Flux<DataBuffer> downloadAttachment(String attachmentPath,
                                               Duration requestTimeout) {
        return downloadAttachment(attachmentPath, requestTimeout, ExternalApiRequestContext.empty());
    }

    /**
     * 下载附件集合接口返回的文件路径，并透传当前 Agent 的调用链上下文。
     *
     * @param attachmentPath 附件集合中的 /upload/ 相对路径。
     * @param requestTimeout 本次文件下载超时时间。
     * @param context        可信调用链上下文。
     * @return 不聚合到内存的附件字节流。
     */
    public Flux<DataBuffer> downloadAttachment(String attachmentPath,
                                               Duration requestTimeout,
                                               ExternalApiRequestContext context) {
        if (!isConfigured()) {
            return Flux.empty();
        }
        URI attachmentUri = attachmentDownloadUri(attachmentPath);
        return downloadAttachmentFromUri(attachmentUri, attachmentPath, requestTimeout, context);
    }

    /**
     * 从已校验的 URI 下载附件，供普通附件与保留原查询编码的知识附件共用既有流式处理。
     */
    private Flux<DataBuffer> downloadAttachmentFromUri(
            URI attachmentUri, String attachmentPath, Duration requestTimeout, ExternalApiRequestContext context) {
        Duration timeout = normalizeTimeout(requestTimeout);
        ExternalApiRequestContext callContext = normalizeContext(context);
        return Flux.defer(() -> {
            long startedAt = System.nanoTime();
            WebClient.RequestHeadersSpec<?> requestSpec = webClient.get()
                    .uri(attachmentUri)
                    .accept(MediaType.ALL);
            applyRequestHeaders(requestSpec, callContext);
            return requestSpec.retrieve()
                    .bodyToFlux(DataBuffer.class)
                    .timeout(timeout)
                    .doOnSubscribe(ignored -> log.info(
                            "GIMS 附件下载请求开始: attachmentPath={}, resolvedUri={}, "
                                    + "timeout={}, traceId={}, requestId={}, runId={}",
                            attachmentPath, attachmentUri, timeout, callContext.traceId(),
                            callContext.requestId(), callContext.runId()))
                    .doOnComplete(() -> log.info(
                            "GIMS 附件下载响应完成: attachmentPath={}, resolvedUri={}, "
                                    + "elapsedMs={}, traceId={}",
                            attachmentPath, attachmentUri, elapsedMillis(startedAt),
                            callContext.traceId()))
                    .doOnError(error -> log.error(
                            "GIMS 附件下载调用失败: attachmentPath={}, resolvedUri={}, "
                                    + "timeout={}, elapsedMs={}, traceId={}, requestId={}, runId={}, "
                                    + "errorType={}, reason={}",
                            attachmentPath, attachmentUri, timeout, elapsedMillis(startedAt),
                            callContext.traceId(), callContext.requestId(), callContext.runId(),
                            error.getClass().getName(), error.getMessage(), error));
        });
    }

    private <T> Mono<T> postJson(String path, Object request, Duration requestTimeout, Class<T> responseType) {
        return postJson(path, request, requestTimeout, ExternalApiRequestContext.empty(), responseType);
    }

    private <T> Mono<T> postJson(String path, Object request, Duration requestTimeout,
                                 ExternalApiRequestContext context, Class<T> responseType) {
        return postJson(path, request, requestTimeout, context, response -> response.bodyToMono(responseType));
    }

    private <T> Mono<T> postJson(String path,
                                 Object request,
                                 Duration requestTimeout,
                                 ParameterizedTypeReference<T> responseType) {
        return postJson(path, request, requestTimeout, ExternalApiRequestContext.empty(), responseType);
    }

    private <T> Mono<T> postJson(String path,
                                 Object request,
                                 Duration requestTimeout,
                                 ExternalApiRequestContext context,
                                 ParameterizedTypeReference<T> responseType) {
        return postJson(path, request, requestTimeout, context, response -> response.bodyToMono(responseType));
    }

    /**
     * 统一发起带可选单值查询参数的外部业务系统 JSON GET 调用。
     */
    private <T> Mono<T> getJson(String path,
                                String queryName,
                                String queryValue,
                                Duration requestTimeout,
                                ExternalApiRequestContext context,
                                Class<T> responseType) {
        if (!isConfigured()) {
            return Mono.empty();
        }
        Duration timeout = normalizeTimeout(requestTimeout);
        ExternalApiRequestContext callContext = normalizeContext(context);
        return Mono.defer(() -> {
            long startedAt = System.nanoTime();
            WebClient.RequestHeadersSpec<?> requestSpec = webClient.get()
                    .uri(uriBuilder -> uriBuilder
                            .path(path)
                            .queryParamIfPresent(queryName, Optional.ofNullable(blankToNull(queryValue)))
                            .build())
                    .accept(MediaType.APPLICATION_JSON);
            applyRequestHeaders(requestSpec, callContext);
            return requestSpec.retrieve()
                    .bodyToMono(responseType)
                    .timeout(timeout)
                    .doOnSubscribe(ignored -> log.info(
                            "调用外部业务 GET 接口: path={}, queryName={}, queryValue={}, "
                                    + "timeout={}, traceId={}, requestId={}, runId={}",
                            path, queryName, queryValue, timeout, callContext.traceId(),
                            callContext.requestId(), callContext.runId()))
                    .doOnNext(result -> log.info(
                            "外部业务 GET 接口调用成功: path={}, queryName={}, queryValue={}, "
                                    + "response={}, elapsedMs={}, traceId={}",
                            path, queryName, queryValue, toLogPayload(result),
                            elapsedMillis(startedAt), callContext.traceId()))
                    .doOnError(error -> log.error(
                            "外部业务 GET 接口调用失败: path={}, queryName={}, queryValue={}, "
                                    + "timeout={}, elapsedMs={}, traceId={}, requestId={}, runId={}, "
                                    + "errorType={}, reason={}",
                            path, queryName, queryValue, timeout, elapsedMillis(startedAt),
                            callContext.traceId(), callContext.requestId(), callContext.runId(),
                            error.getClass().getName(), error.getMessage(), error));
        });
    }

    /**
     * 统一发起带多个必填查询参数的外部业务系统 JSON GET 调用。
     * 参数由调用方法完成校验后传入，保留插入顺序以便日志与问题复现。
     */
    private <T> Mono<T> getJson(String path,
                                Map<String, String> queryParameters,
                                Duration requestTimeout,
                                ExternalApiRequestContext context,
                                Class<T> responseType) {
        if (!isConfigured()) {
            return Mono.empty();
        }
        Duration timeout = normalizeTimeout(requestTimeout);
        ExternalApiRequestContext callContext = normalizeContext(context);
        Map<String, String> parameters = new LinkedHashMap<>(queryParameters);
        return Mono.defer(() -> {
            long startedAt = System.nanoTime();
            WebClient.RequestHeadersSpec<?> requestSpec = webClient.get()
                    .uri(uriBuilder -> {
                        var builder = uriBuilder.path(path);
                        parameters.forEach(builder::queryParam);
                        return builder.build();
                    })
                    .accept(MediaType.APPLICATION_JSON);
            applyRequestHeaders(requestSpec, callContext);
            return requestSpec.retrieve()
                    .bodyToMono(responseType)
                    .timeout(timeout)
                    .doOnSubscribe(ignored -> log.info(
                            "调用外部业务 GET 接口: path={}, queryParameters={}, timeout={}, traceId={}, requestId={}, runId={}",
                            path, parameters, timeout, callContext.traceId(), callContext.requestId(), callContext.runId()))
                    .doOnNext(result -> logExternalResponse(path, callContext, result))
                    .doOnError(error -> logExternalError(path, timeout, callContext, error));
        });
    }

    /**
     * 发起保留空查询参数的外部 JSON GET 调用，用于兼容下游将空值与缺参区分处理的接口。
     */
    private <T> Mono<T> getJsonIncludingEmptyValue(String path,
                                                   String queryName,
                                                   String queryValue,
                                                   Duration requestTimeout,
                                                   ExternalApiRequestContext context,
                                                   Class<T> responseType) {
        if (!isConfigured()) {
            return Mono.empty();
        }
        Duration timeout = normalizeTimeout(requestTimeout);
        ExternalApiRequestContext callContext = normalizeContext(context);
        String value = queryValue == null ? "" : queryValue;
        return Mono.defer(() -> {
            WebClient.RequestHeadersSpec<?> requestSpec = webClient.get()
                    .uri(uriBuilder -> uriBuilder.path(path).queryParam(queryName, value).build())
                    .accept(MediaType.APPLICATION_JSON);
            applyRequestHeaders(requestSpec, callContext);
            return requestSpec.retrieve()
                    .bodyToMono(responseType)
                    .timeout(timeout)
                    .doOnSubscribe(ignored -> log.info(
                            "调用外部业务 GET 接口: path={}, queryName={}, queryValue={}, timeout={}, traceId={}, requestId={}, runId={}",
                            path, queryName, value, timeout, callContext.traceId(),
                            callContext.requestId(), callContext.runId()))
                    .doOnNext(result -> logExternalResponse(path, callContext, result))
                    .doOnError(error -> logExternalError(path, timeout, callContext, error));
        });
    }

    /**
     * 统一发起外部业务系统 JSON POST 调用，保持外部接口的直连客户端和超时语义一致。
     *
     * @param path              外部接口相对路径。
     * @param request           请求体。
     * @param requestTimeout    本次 HTTP 调用超时时间。
     * @param responseExtractor 响应体解析策略。
     * @return 结构化的外部接口响应。
     */
    private <T> Mono<T> postJson(String path,
                                 Object request,
                                 Duration requestTimeout,
                                 ExternalApiRequestContext context,
                                 java.util.function.Function<WebClient.ResponseSpec, Mono<T>> responseExtractor) {
        if (!isConfigured()) {
            return Mono.empty();
        }
        if (request == null) {
            return Mono.error(new IllegalArgumentException("外部接口请求体不能为空"));
        }
        Duration timeout = normalizeTimeout(requestTimeout);
        ExternalApiRequestContext callContext = normalizeContext(context);
        // 请求对象及 ObjectNode 属于 Jackson 2；Boot 4 的默认 HTTP 编码器使用 Jackson 3。
        // 在此固定 JSON 原字节，避免树节点被当成 bean 再编码而丢失业务字段。
        return Mono.fromCallable(() -> objectMapper.writeValueAsBytes(request)).flatMap(body -> {
            WebClient.RequestBodySpec requestSpec = webClient.post()
                    .uri(path)
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON);
            applyRequestHeaders(requestSpec, callContext);
            WebClient.ResponseSpec response = requestSpec
                    .bodyValue(body)
                    .retrieve();
            return responseExtractor.apply(response)
                    .timeout(timeout)
                    .doOnSubscribe(ignored -> logExternalRequest(path, timeout, callContext, request))
                    .doOnNext(result -> logExternalResponse(path, callContext, result))
                    .doOnError(error -> logExternalError(path, timeout, callContext, error));
        });
    }

    /**
     * 记录外部接口调用摘要，并在 DEBUG 输出完整业务请求体。
     */
    private void logExternalRequest(String path,
                                    Duration timeout,
                                    ExternalApiRequestContext context,
                                    Object request) {
        log.info("调用外部业务接口: path={}, timeout={}, traceId={}, requestId={}, runId={}",
                path, timeout, context.traceId(), context.requestId(), context.runId());
        externalDiagnostics(path, context).debugRequest(request);
    }

    /**
     * 记录外部接口成功摘要，只输出返参类型和序列化长度。
     */
    private void logExternalResponse(String path, ExternalApiRequestContext context, Object response) {
        log.info("外部业务接口调用成功: path={}, traceId={}", path, context.traceId());
        if (log.isDebugEnabled()) {
            String serialized = toLogPayload(response);
            log.debug("外部业务接口响应摘要: path={}, traceId={}, payloadType={}, payloadLength={}",
                    path, context.traceId(), payloadType(response), serialized.length());
        }
    }

    /**
     * 记录结构化调用失败摘要，并在 DEBUG 输出完整错误响应体和异常栈。
     */
    private void logExternalError(String path,
                                  Duration timeout,
                                  ExternalApiRequestContext context,
                                  Throwable error) {
        log.debug("外部业务接口失败时配置: path={}, timeout={}", path, timeout);
        externalDiagnostics(path, context).errorFailure(error);
    }

    private OutboundCallDiagnostics.HttpCall externalDiagnostics(
            String path,
            ExternalApiRequestContext context) {
        CallerContext callerContext = new CallerContext(
                context.tenantId(), context.userId(), context.traceId(), context.requestId(), context.runId());
        return OutboundCallDiagnostics.http(log, "external-business-api", path)
                .operation("外部业务 JSON POST")
                .context(callerContext);
    }

    /**
     * 将外部接口出入参转换为 JSON，避免日志依赖对象默认 toString 实现。
     */
    private String toLogPayload(Object payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException exception) {
            return "<JSON serialization failed: " + exception.getMessage() + ">";
        }
    }

    private String payloadType(Object payload) {
        return payload == null ? "null" : payload.getClass().getSimpleName();
    }

    /**
     * 计算下游调用耗时，用于定位连接、下载和响应解析阶段的慢请求。
     */
    private long elapsedMillis(long startedAt) {
        return Duration.ofNanos(System.nanoTime() - startedAt).toMillis();
    }

    /**
     * 将认证头和可用的链路、用户上下文写入每一次外部请求。
     *
     * @param requestSpec WebClient 请求构建器。
     * @param context     外部调用上下文。
     */
    private void applyRequestHeaders(WebClient.RequestHeadersSpec<?> requestSpec,
                                     ExternalApiRequestContext context) {
        applyAuthenticationHeaders(requestSpec);
        addHeader(requestSpec, CallerContextHeaders.TRACE_ID, context.traceId());
        addHeader(requestSpec, CallerContextHeaders.REQUEST_ID, context.requestId());
        addHeader(requestSpec, CallerContextHeaders.RUN_ID, context.runId());
        addHeader(requestSpec, CallerContextHeaders.TENANT_ID, context.tenantId());
        addHeader(requestSpec, CallerContextHeaders.USER_ID, context.userId());
    }

    /**
     * 按 ak、sk 和当前毫秒时间戳生成 MD5 签名；sk 只参与本地计算，不传给下游。
     */
    private void applyAuthenticationHeaders(WebClient.RequestHeadersSpec<?> requestSpec) {
        authenticationHeaders().forEach(requestSpec::header);
    }

    private Map<String, String> authenticationHeaders() {
        if (!StringUtils.hasText(accessKey) || !StringUtils.hasText(secretKey)) {
            throw new AgentPlatformException(
                    AgentPlatformErrorCode.DEPENDENCY_NOT_CONFIGURED,
                    "GIMS 外部接口 ak 或 sk 未配置");
        }
        if (!StringUtils.hasText(secretKey) || secretKey.indexOf('\r') >= 0 || secretKey.indexOf('\n') >= 0) {
            throw new AgentPlatformException(
                    AgentPlatformErrorCode.DEPENDENCY_NOT_CONFIGURED,
                    "GIMS 外部接口签名凭证不可用");
        }
        String timestamp = String.valueOf(System.currentTimeMillis());
        return Map.of(ACCESS_KEY_HEADER, accessKey, TIMESTAMP_HEADER, timestamp,
                SIGNATURE_HEADER, md5(accessKey + secretKey + timestamp));
    }

    /**
     * 供投资登录适配器复用现有签名；签名只发送到已配置的 GIMS 同源地址，不记录票据或用户正文。
     */
    public void authenticateTicketRequest(URI target, WebClient.RequestHeadersSpec<?> requestSpec) {
        if (!isConfigured()) {
            throw new com.shenzhenenergy.newplatform.core.ApiException(503,
                    "AUTH_CREDENTIAL_UNAVAILABLE", "GIMS 现有接口鉴权尚未配置");
        }
        if (!sameOrigin(URI.create(baseUrl), target)) {
            throw new com.shenzhenenergy.newplatform.core.ApiException(400,
                    "AUTH_VERIFY_URL_INVALID", "投资票据校验地址必须与已配置的 GIMS 地址同源");
        }
        applyAuthenticationHeaders(requestSpec);
    }

    /** 通用 HTTP 能力复用已配置 GIMS 同源地址的签名，不限制业务接口路径。 */
    public Map<String, String> httpRequestHeaders(URI target) {
        if (!isConfigured()) {
            throw new com.shenzhenenergy.newplatform.core.ApiException(424,
                    "HTTP_CREDENTIALS_MISSING", "GIMS 签名凭证尚未配置");
        }
        if (!sameOrigin(URI.create(baseUrl), target)) {
            throw new com.shenzhenenergy.newplatform.core.ApiException(422,
                    "HTTP_GIMS_TARGET_INVALID", "GIMS 请求地址的协议、域名和端口须与部署配置一致");
        }
        return authenticationHeaders();
    }

    private static boolean sameOrigin(URI expected, URI target) {
        int expectedPort = expected.getPort() >= 0 ? expected.getPort() : ("https".equals(expected.getScheme()) ? 443 : 80);
        int targetPort = target.getPort() >= 0 ? target.getPort() : ("https".equals(target.getScheme()) ? 443 : 80);
        return expected.getScheme().equalsIgnoreCase(target.getScheme())
                && expected.getHost().equalsIgnoreCase(target.getHost()) && expectedPort == targetPort;
    }

    private void addHeader(WebClient.RequestHeadersSpec<?> requestSpec, String name, String value) {
        if (StringUtils.hasText(value)) {
            requestSpec.header(name, value);
        }
    }

    /**
     * 校验外部 GET 接口的必填查询参数，并返回去除首尾空白后的值。
     */
    private String requireQueryParameter(String value, String errorMessage) {
        if (!StringUtils.hasText(value)) {
            throw new AgentPlatformException(AgentPlatformErrorCode.VALIDATION_FAILED, errorMessage);
        }
        return value.trim();
    }

    /**
     * 将合同接口金额写入新版资金汇总，并以费用报销和合同已支付金额重新计算支出指标。
     * 合同接口业务失败时中止合并，避免把未知金额按零值写入报表。
     */
    private GetOverseasProjectFundsNewResponse mergeContractTotals(
            String code,
            GetOverseasProjectFundsNewResponse fundsResponse,
            GetContractTotalDataResponse contractResponse,
            ExternalApiRequestContext context) {
        if (fundsResponse == null || fundsResponse.list == null) {
            log.warn("新版境外项目资金汇总缺少可合并数据: projectId={}, traceId={}, requestId={}, runId={}",
                    code, context.traceId(), context.requestId(), context.runId());
            return fundsResponse;
        }
        if (!isSuccessfulResponse(fundsResponse.code)) {
            log.warn("新版境外项目资金汇总接口业务失败: projectId={}, fundsCode={}, traceId={}, requestId={}, runId={}",
                    code, fundsResponse.code, context.traceId(), context.requestId(), context.runId());
            return fundsResponse;
        }
        if (contractResponse == null || !isSuccessfulResponse(contractResponse.code)) {
            String message = contractResponse == null || !StringUtils.hasText(contractResponse.msg)
                    ? "合同总额接口未返回成功业务码" : contractResponse.msg.trim();
            throw new AgentPlatformException(AgentPlatformErrorCode.DOWNSTREAM_UNAVAILABLE,
                    "合同总额查询失败: " + message);
        }

        GetOverseasProjectFundsNewData funds = fundsResponse.list;
        funds.totalAmountSigned = decimalOrZero(contractResponse.contractSigningTotal);
        funds.totalContractAmount = decimalOrZero(contractResponse.contractPaymentTotal);
        funds.totalExpenditure = decimalOrZero(funds.totalReimbursementAmount).add(funds.totalContractAmount);
        funds.totalProportion = percentage(funds.totalExpenditure, funds.totalInvestment);
        log.info("新版境外项目资金汇总已合并合同金额: projectId={}, totalAmountSigned={}, totalContractAmount={}, "
                        + "totalExpenditure={}, totalProportion={}, traceId={}, requestId={}, runId={}",
                code, funds.totalAmountSigned, funds.totalContractAmount, funds.totalExpenditure,
                funds.totalProportion, context.traceId(), context.requestId(), context.runId());
        return fundsResponse;
    }

    /**
     * 汇总合同明细的当月与累计完成金额，空明细或空金额均按零处理，保证前端可直接展示合计。
     */
    private QueryContractDataNewResponse summarizeQueryContractDataNew(QueryContractDataNewResponse response) {
        BigDecimal monthlyCompletedTotal = BigDecimal.ZERO;
        BigDecimal cumulativeCompletedTotal = BigDecimal.ZERO;
        Map<String, BigDecimal> monthlyCompletedTotalByContractCode = new LinkedHashMap<>();
        Map<String, BigDecimal> cumulativeCompletedTotalByContractCode = new LinkedHashMap<>();
        if (response.list != null) {
            for (var record : response.list) {
                if (record == null) {
                    continue;
                }
                monthlyCompletedTotal = monthlyCompletedTotal.add(decimalOrZero(record.mon_money));
                cumulativeCompletedTotal = cumulativeCompletedTotal.add(decimalOrZero(record.cmon_comp_money));
                if (StringUtils.hasText(record.contract_code)) {
                    // 合同编号是弹窗主行的分组依据，为避免 null key 无法序列化，空编号不参与按合同汇总。
                    String contractCode = record.contract_code.trim();
                    monthlyCompletedTotalByContractCode.merge(contractCode, decimalOrZero(record.mon_money), BigDecimal::add);
                    cumulativeCompletedTotalByContractCode.merge(contractCode,
                            decimalOrZero(record.cmon_comp_money), BigDecimal::add);
                }
            }
        }
        response.monthlyCompletedTotal = monthlyCompletedTotal;
        response.cumulativeCompletedTotal = cumulativeCompletedTotal;
        response.monthlyCompletedTotalByContractCode = monthlyCompletedTotalByContractCode;
        response.cumulativeCompletedTotalByContractCode = cumulativeCompletedTotalByContractCode;
        return response;
    }

    /**
     * 统一判断外部业务接口是否返回成功码，避免将失败响应中的空金额覆盖资金汇总。
     */
    private boolean isSuccessfulResponse(Long code) {
        return Long.valueOf(200L).equals(code);
    }

    /**
     * 将上游缺失金额按零处理，兼容平台对无发生额字段返回 null 的情形。
     */
    private BigDecimal decimalOrZero(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    /**
     * 按资金报表既有规则计算百分比，投资总额为零或缺失时不构造无意义比例。
     */
    private String percentage(BigDecimal expenditure, BigDecimal investment) {
        if (investment == null || investment.signum() == 0 || expenditure == null) {
            return "--";
        }
        BigDecimal proportion = expenditure.divide(investment, 6, RoundingMode.HALF_UP)
                .multiply(BigDecimal.valueOf(100));
        return proportion.setScale(1, RoundingMode.HALF_UP).toPlainString() + "%";
    }

    /**
     * 使用 UTF-8 和小写十六进制生成外部接口要求的 MD5 签名。
     */
    private String md5(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("MD5");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("当前 JDK 不支持 MD5 签名算法", exception);
        }
    }

    private CreateAndPutProjectInformationResponse toCreateAndPutProjectInformationResponse(
            ResponseBodyStructure rawResponse) {
        CreateAndPutProjectInformationResponse response = new CreateAndPutProjectInformationResponse();
        response.code = rawResponse.code;
        response.msg = rawResponse.msg;
        response.result = parseObjectResult(
                rawResponse.result,
                CreateAndPutProjectInformationResult.class,
                "createAndPutProjectInformation"
        );
        return response;
    }

    private GetPermissionLogicResponse toGetPermissionLogicResponse(ResponseBodyStructure rawResponse) {
        GetPermissionLogicResponse response = new GetPermissionLogicResponse();
        response.code = rawResponse.code;
        response.msg = rawResponse.msg;
        response.result = parseStringListResult(rawResponse.result, "getPermissionLogic");
        return response;
    }

    private <T> T parseObjectResult(String rawResult, Class<T> type, String operation) {
        if (!StringUtils.hasText(rawResult) || "null".equalsIgnoreCase(rawResult.trim())) {
            return null;
        }
        try {
            return objectMapper.readValue(rawResult, type);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException(operation + " 返参 result 不是预期 JSON 对象", exception);
        }
    }

    private List<String> parseStringListResult(String rawResult, String operation) {
        if (!StringUtils.hasText(rawResult) || "null".equalsIgnoreCase(rawResult.trim())) {
            return List.of();
        }
        try {
            return objectMapper.readValue(rawResult, new TypeReference<List<String>>() {
            });
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException(operation + " 返参 result 不是预期 JSON 字符串数组", exception);
        }
    }

    /**
     * 校验并编码附件集合返回的相对路径，禁止把该方法扩展成任意 URL 下载入口。
     */
    private URI attachmentUri(String attachmentPath) {
        if (!StringUtils.hasText(attachmentPath)) {
            throw new AgentPlatformException(
                    AgentPlatformErrorCode.VALIDATION_FAILED,
                    "附件下载路径不能为空");
        }
        String value = attachmentPath.trim();
        if (!value.startsWith("/upload/") || value.startsWith("//") || containsControl(value)) {
            throw new AgentPlatformException(
                    AgentPlatformErrorCode.VALIDATION_FAILED,
                    "附件下载路径必须是 /upload/ 下的相对路径");
        }
        try {
            // GIMS 可能返回原始中文或已编码路径，统一解码校验后再编码一次。
            UriComponents parsed = UriComponentsBuilder.fromUriString(value).build();
            if (parsed.getScheme() != null || parsed.getHost() != null || parsed.getFragment() != null) {
                throw invalidAttachmentPath();
            }
            String decodedPath = UriUtils.decode(parsed.getPath(), StandardCharsets.UTF_8);
            validateAttachmentPath(decodedPath);

            UriComponentsBuilder rebuilt = UriComponentsBuilder.fromPath("/gims").path(decodedPath);
            parsed.getQueryParams().forEach((name, values) -> {
                String decodedName = UriUtils.decode(name, StandardCharsets.UTF_8);
                if (containsControl(decodedName)) {
                    throw invalidAttachmentPath();
                }
                for (String queryValue : values) {
                    String decodedValue = queryValue == null
                            ? null
                            : UriUtils.decode(queryValue, StandardCharsets.UTF_8);
                    if (containsControl(decodedValue)) {
                        throw invalidAttachmentPath();
                    }
                    rebuilt.queryParam(decodedName, decodedValue);
                }
            });
            return rebuilt
                    .build()
                    .encode(StandardCharsets.UTF_8)
                    .toUri();
        } catch (RuntimeException exception) {
            if (exception instanceof AgentPlatformException platformException) {
                throw platformException;
            }

            throw invalidAttachmentPath();
        }
    }

    /**
     * 将安全的附件相对路径解析到已配置的 GIMS 主机，避免相对 URI 落到 localhost:80。
     */
    private URI attachmentDownloadUri(String attachmentPath) {
        URI relativeUri = attachmentUri(attachmentPath);
        try {
            return URI.create(baseUrl).resolve(relativeUri);
        } catch (IllegalArgumentException exception) {
            throw new AgentPlatformException(
                    AgentPlatformErrorCode.DEPENDENCY_NOT_CONFIGURED,
                    "外部业务系统 baseUrl 格式不正确");
        }
    }

    private void validateAttachmentPath(String decodedPath) {
        if (!StringUtils.hasText(decodedPath)
                || !decodedPath.startsWith("/upload/")
                || decodedPath.indexOf('\\') >= 0
                || containsControl(decodedPath)) {
            throw invalidAttachmentPath();
        }
        for (String segment : decodedPath.split("/", -1)) {
            if (".".equals(segment) || "..".equals(segment)) {
                throw invalidAttachmentPath();
            }
        }
    }

    private boolean containsControl(String value) {
        if (value == null) {
            return false;
        }
        return value.chars().anyMatch(character -> Character.isISOControl(character));
    }

    private AgentPlatformException invalidAttachmentPath() {
        return new AgentPlatformException(
                AgentPlatformErrorCode.VALIDATION_FAILED,
                "附件下载路径格式不正确");
    }

    private Duration normalizeTimeout(Duration requestTimeout) {
        return requestTimeout == null ? Duration.ofSeconds(60) : requestTimeout;
    }

    private ExternalApiRequestContext normalizeContext(ExternalApiRequestContext context) {
        return context == null ? ExternalApiRequestContext.empty() : context;
    }

    private String blankToNull(String value) {
        return StringUtils.hasText(value) ? value.trim() : null;
    }

    /**
     * 将多个项目编码过滤空值后按原顺序拼接为逗号分隔的单个查询参数。
     */
    private String joinCodes(List<String> codes) {
        if (codes == null || codes.isEmpty()) {
            return null;
        }
        return codes.stream()
                .filter(StringUtils::hasText)
                .map(String::trim)
                .collect(Collectors.joining(","));
    }

    private String firstNonBlank(String first, String second) {
        if (StringUtils.hasText(first)) {
            return first;
        }
        return StringUtils.hasText(second) ? second : "";
    }

    /**
     * 校验资金汇总返回的 URL 仅指向约定的科目明细 GET 接口，避免把快照字段扩展成任意外部请求入口。
     *
     * @param detailUrl 资金汇总接口返回的完整明细 URL。
     * @return 可直接由外部 WebClient 调用的安全 URI。
     */
    private URI fundsDetailUri(String detailUrl) {
        if (!StringUtils.hasText(detailUrl)) {
            throw new AgentPlatformException(AgentPlatformErrorCode.VALIDATION_FAILED, "资金汇总未返回科目明细 URL");
        }
        try {
            URI uri = URI.create(detailUrl.trim());
            boolean supportedScheme = "http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme());
            if (!supportedScheme || !StringUtils.hasText(uri.getHost()) || StringUtils.hasText(uri.getUserInfo())
                    || !StringUtils.hasText(uri.getPath()) || !uri.getPath().endsWith(GET_PROJECT_DETAILS_TABLE_ROUTE)) {
                throw invalidFundsDetailUrl();
            }
            return uri;
        } catch (IllegalArgumentException exception) {
            throw invalidFundsDetailUrl();
        }
    }

    /**
     * 统一返回资金汇总科目明细 URL 的校验失败语义。
     */
    private AgentPlatformException invalidFundsDetailUrl() {
        return new AgentPlatformException(AgentPlatformErrorCode.VALIDATION_FAILED,
                "资金汇总返回的科目明细 URL 不合法");
    }

    private String normalizeBaseUrl(String value) {
        if (!StringUtils.hasText(value)) {
            return "";
        }
        String trimmed = value.trim();
        return trimmed.endsWith("/") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
    }

}
