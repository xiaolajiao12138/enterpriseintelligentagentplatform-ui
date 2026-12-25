package com.shenzhenenergy.newplatform.persistence.access;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** access领域固定实体SQL接口。 */
@Mapper
public interface AccessMapper {
    /** 仅查询本人的有效资源类型，供必要维护导航入口使用。 */
    List<String> ownedResourceTypes(@Param("userId") String userId);
    /** 按ID读取资源包，含迁移墓碑。 */
    ResourceBundleRow findResourceBundle(@Param("id") String id);
    /** 查询有效资源包。 */
    List<ResourceBundleRow> listResourceBundles();
    /** 插入已拆列的资源包。 */
    int insertResourceBundle(@Param("row") ResourceBundleRow row);
    /** 乐观锁更新资源包。 */
    int updateResourceBundle(@Param("row") ResourceBundleRow row,@Param("expectedVersion") long expectedVersion);
    /** 逻辑删除资源包。 */
    int deleteResourceBundle(@Param("id") String id);
    /** 按ID读取资源包授权，含迁移墓碑。 */
    BundleGrantRow findBundleGrant(@Param("id") String id);
    /** 查询有效资源包授权。 */
    List<BundleGrantRow> listBundleGrants();
    /** 插入已拆列的资源包授权。 */
    int insertBundleGrant(@Param("row") BundleGrantRow row);
    /** 乐观锁更新资源包授权。 */
    int updateBundleGrant(@Param("row") BundleGrantRow row,@Param("expectedVersion") long expectedVersion);
    /** 逻辑删除资源包授权。 */
    int deleteBundleGrant(@Param("id") String id);
    /** 按ID读取资源收藏，含迁移墓碑。 */
    FavoriteRow findFavorite(@Param("id") String id);
    /** 查询有效资源收藏。 */
    List<FavoriteRow> listFavorites();
    /** 插入已拆列的资源收藏。 */
    int insertFavorite(@Param("row") FavoriteRow row);
    /** 乐观锁更新资源收藏。 */
    int updateFavorite(@Param("row") FavoriteRow row,@Param("expectedVersion") long expectedVersion);
    /** 逻辑删除资源收藏。 */
    int deleteFavorite(@Param("id") String id);
    /** 查询有效资源包成员。 */
    List<BundleItemRow> listBundleItems(@Param("id") String id);

    /**
     * 历史成员保留原引用，转授仅使用当前未删除的资源。
     */
    List<String> activeBundleResourceIds(@Param("bundleId") String bundleId);

    /**
     * 单条SQL同时读取包名称、版本、资源和菜单，空包仍返回主行。
     */
    List<BundleAuditResourceRow> auditBundleResources(@Param("bundleIds") List<String> bundleIds);

    /**
     * 配置变动前读取仍存在的直接、角色和 API Key 绑定关系。
     */
    List<java.util.Map<String, Object>> auditBundleAudiences(@Param("bundleIds") List<String> bundleIds);

    /**
     * 只返回已删除成员的标识、名称和类型，不读取配置或正文。
     */
    List<java.util.Map<String, Object>> cleanedBundleResources(@Param("bundleId") String bundleId);

    /**
     * 判断清理后是否仍保留有效菜单内容。
     */
    boolean hasBundleMenus(@Param("bundleId") String bundleId);
    /** 仅为已删除资源包装配最后一次成员快照，排除更早移除项。 */
    List<BundleItemRow> listBundleSnapshotItems(@Param("id") String id);
    /** 保留墓碑地移除旧资源包成员。 */
    int clearBundleItems(@Param("id") String id,@Param("at") java.sql.Timestamp at);
    /** 恢复显式重新添加的资源包成员。 */
    int restoreBundleItem(@Param("row") BundleItemRow row);
    /** 仅不存在时插入资源包成员。 */
    int insertBundleItem(@Param("row") BundleItemRow row);
    /** 查询有效资源包授权动作。 */
    List<BundleGrantActionRow> listBundleGrantActions(@Param("id") String id);
    /** 仅为已删除包授权装配最后一次动作快照。 */
    List<BundleGrantActionRow> listBundleGrantSnapshotActions(@Param("id") String id);
    /** 保留墓碑地移除旧资源包授权动作。 */
    int clearBundleGrantActions(@Param("id") String id,@Param("at") java.sql.Timestamp at);
    /** 恢复显式重新添加的资源包授权动作。 */
    int restoreBundleGrantAction(@Param("row") BundleGrantActionRow row);
    /** 仅不存在时插入资源包授权动作。 */
    int insertBundleGrantAction(@Param("row") BundleGrantActionRow row);
    /** 按资源包查询授权。 */
    List<BundleGrantRow> bundleGrantsFor(@Param("bundleId") String bundleId);
    /** 按主体查询收藏。 */
    List<FavoriteRow> favoritesFor(@Param("principalId") String principalId);
    /** 按原收藏合成ID批量读取，保持历史ID匹配语义。 */
    List<FavoriteRow> favoritesByIds(@Param("ids") List<String> ids);
    /** 在候选资源内一次求个人、组织及资源包的有效动作并集。 */
    List<ResourceActionRow> grantedActionsForResources(@Param("userId") String userId,@Param("orgIds") List<String> orgIds,@Param("resourceIds") List<String> resourceIds);
    /** 批量查询Key绑定包中的候选资源，不继承人员或组织授权。 */
    List<String> keyResourceIds(@Param("keyId") String keyId,@Param("resourceIds") List<String> resourceIds);
    /** SQL匹配包成员、主体与动作，独立保留授权来源。 */
    List<java.util.Map<String,Object>> matchingBundleActions(@Param("userId") String userId,@Param("orgIds") List<String> orgIds,@Param("resourceId") String resourceId,@Param("action") String action);
    List<java.util.Map<String,Object>> bundleAudiences(@Param("bundleId") String bundleId,@Param("resourceId") String resourceId);
    /** 查询Key可用包中的当前资源成员。 */
    List<String> keyBundleIdsForResource(@Param("keyId") String keyId,@Param("resourceId") String resourceId);
    /** SQL求可用资源ID并集，角色与Key语义保持不变。 */
    List<String> accessibleResourceIds(@Param("userId") String userId,@Param("orgIds") List<String> orgIds,@Param("action") String action,@Param("admin") boolean admin,@Param("keyId") String keyId);
    /** 递归组织关系检查，避免加载组织全表。 */
    boolean isDescendant(@Param("orgId") String orgId,@Param("ancestorId") String ancestorId);
    /** 依据当前可转授成员和既有空包清理规则筛选资源包。 */
    List<ResourceBundleRow> manageableBundles(@Param("userId") String userId,@Param("admin") boolean admin,@Param("allocator") boolean allocator,@Param("resourceIds") List<String> resourceIds);
}
