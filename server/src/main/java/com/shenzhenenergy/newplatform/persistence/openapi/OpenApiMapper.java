package com.shenzhenenergy.newplatform.persistence.openapi;

import java.util.List;
import com.shenzhenenergy.newplatform.core.PageRequest;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** openapi领域固定实体SQL接口。 */
@Mapper
public interface OpenApiMapper {
    /** 按ID读取平台API Key，含迁移墓碑。 */
    ApiKeyRow findApiKey(@Param("id") String id);
    /** 查询有效平台API Key。 */
    List<ApiKeyRow> listApiKeys();
    /** 按filter筛选Key，page为空保留原完整列表，否则由SQL分页。 */
    List<ApiKeyRow> queryApiKeys(@Param("filter") ApiKeyFilter filter,@Param("page") PageRequest page);
    /** 统计满足相同filter的Key总数。 */
    long countApiKeys(@Param("filter") ApiKeyFilter filter);
    /** 插入已拆列的平台API Key。 */
    int insertApiKey(@Param("row") ApiKeyRow row);
    /** 乐观锁更新平台API Key。 */
    int updateApiKey(@Param("row") ApiKeyRow row,@Param("expectedVersion") long expectedVersion);
    /** 逻辑删除平台API Key。 */
    int deleteApiKey(@Param("id") String id);
    /** 按ID读取Key请求审计，含迁移墓碑。 */
    ApiRequestRow findApiRequest(@Param("id") String id);
    /** 查询有效Key请求审计。 */
    List<ApiRequestRow> listApiRequests();
    /** 插入已拆列的Key请求审计。 */
    int insertApiRequest(@Param("row") ApiRequestRow row);
    /** 乐观锁更新Key请求审计。 */
    int updateApiRequest(@Param("row") ApiRequestRow row,@Param("expectedVersion") long expectedVersion);
    /** 逻辑删除Key请求审计。 */
    int deleteApiRequest(@Param("id") String id);
    /** 查询有效Key接口范围。 */
    List<ApiKeyScopeRow> listApiKeyScopes(@Param("id") String id);
    /** 保留墓碑地移除旧Key接口范围。 */
    int clearApiKeyScopes(@Param("id") String id,@Param("at") java.sql.Timestamp at);
    /** 恢复显式重新添加的Key接口范围。 */
    int restoreApiKeyScope(@Param("row") ApiKeyScopeRow row);
    /** 仅不存在时插入Key接口范围。 */
    int insertApiKeyScope(@Param("row") ApiKeyScopeRow row);
    /** 查询有效Key资源包绑定。 */
    List<ApiKeyBundleRow> listApiKeyBundles(@Param("id") String id);
    /** 保留墓碑地移除旧Key资源包绑定。 */
    int clearApiKeyBundles(@Param("id") String id,@Param("at") java.sql.Timestamp at);
    /** 恢复显式重新添加的Key资源包绑定。 */
    int restoreApiKeyBundle(@Param("row") ApiKeyBundleRow row);
    /** 仅不存在时插入Key资源包绑定。 */
    int insertApiKeyBundle(@Param("row") ApiKeyBundleRow row);
    /** 按包查询尚未吊销Key，供既有扩容权限检查使用。 */
    List<ApiKeyRow> apiKeysByBundle(@Param("bundleId") String bundleId);
    /** 在数据库按Key、时间、路径和终态筛请求。 */
    List<ApiRequestRow> queryRequests(@Param("filter") ApiRequestFilter filter);
    /** 查询满足filter的一页审计请求，排序与原完整列表一致。 */
    List<ApiRequestRow> queryRequestsPage(@Param("filter") ApiRequestFilter filter,@Param("page") PageRequest page);
    /** 聚合已筛选请求，不关联多值关系导致倍增。 */
    ApiRequestSummary requestSummary(@Param("filter") ApiRequestFilter filter);
    /** 使用EXISTS关联请求后聚合每条模型调用。 */
    ApiUsageSummary usageSummary(@Param("filter") ApiRequestFilter filter);
    /** 按调用时模型和版本汇总。 */
    List<ApiModelSummary> modelSummary(@Param("filter") ApiRequestFilter filter);
    /** 查询单个HTTP请求关联的模型调用。 */
    List<ApiUsageRow> requestUsage(@Param("keyId") String keyId,@Param("requestId") String requestId);
    /** 查询单个HTTP请求关联的Run，非Run调用不会伪造运行。 */
    List<ApiRunRow> requestRuns(@Param("keyId") String keyId,@Param("requestId") String requestId);
}
