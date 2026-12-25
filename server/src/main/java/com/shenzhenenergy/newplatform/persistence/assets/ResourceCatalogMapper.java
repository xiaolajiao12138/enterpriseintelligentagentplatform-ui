package com.shenzhenenergy.newplatform.persistence.assets;

import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 资源目录及其授权、资源包的分页读取；仅返回当页ID，复用原领域投影。 */
@Mapper
public interface ResourceCatalogMapper {
    /** 统计权限并集及文本、分类等筛选之后的资源总数。 */
    long countResources(@Param("filter") ResourceCatalogFilter filter);
    /** 在数据库中按稳定顺序读取可见资源页，避免先全量装配定义。 */
    List<String> resourceIds(@Param("filter") ResourceCatalogFilter filter, @Param("offset") int offset, @Param("limit") int limit);
    /** 当前可见目录的唯一非空分类，提供跨页完整筛选候选。 */
    List<String> categories(@Param("filter") ResourceCatalogFilter filter);
    /** 当前可见版本的唯一标签，不读取不可见草稿。 */
    List<String> tags(@Param("filter") ResourceCatalogFilter filter);
    /** 可见模型厂商，空厂商沿用界面“未登记”选项。 */
    List<String> providers(@Param("filter") ResourceCatalogFilter filter);
    /** 可见模型协议，空协议沿用OPENAI_COMPATIBLE选项。 */
    List<String> protocols(@Param("filter") ResourceCatalogFilter filter);
    /** 按原有资源包清理、角色及全部有效成员权限统计可管理包。 */
    long countBundles(@Param("userId") String userId, @Param("admin") boolean admin, @Param("allocator") boolean allocator, @Param("resourceIds") List<String> resourceIds, @Param("q") String q);
    /** 在原管理权限范围内读取资源包页。 */
    List<String> bundleIds(@Param("userId") String userId, @Param("admin") boolean admin, @Param("allocator") boolean allocator, @Param("resourceIds") List<String> resourceIds, @Param("q") String q, @Param("offset") int offset, @Param("limit") int limit);
    /** 调用者先核验包管理权限，再统计指定包的有效授权来源。 */
    long countBundleGrants(@Param("bundleId") String bundleId);
    /** 只读取已核验包的一页有效授权来源。 */
    List<String> bundleGrantIds(@Param("bundleId") String bundleId, @Param("offset") int offset, @Param("limit") int limit);
}
