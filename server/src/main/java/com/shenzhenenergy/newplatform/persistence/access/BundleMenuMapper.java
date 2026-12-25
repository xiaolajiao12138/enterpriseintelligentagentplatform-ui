package com.shenzhenenergy.newplatform.persistence.access;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import java.sql.Timestamp;
import java.util.List;

/** 菜单成员和当前主体菜单授权查询；所有SQL保持在对应Mapper XML中。 */
@Mapper
public interface BundleMenuMapper {
    /** 批量读取资源包内有效菜单，避免目录逐个访问菜单表。 */
    List<BundleMenuRow> forBundles(@Param("bundleIds") List<String> bundleIds);
    /** 将原有效菜单关系标为移除，后续按当前提交集合恢复或新增。 */
    int clear(@Param("bundleId") String bundleId, @Param("at") Timestamp at);
    /** 恢复已有菜单关系并更新顺序，返回实际更新行数。 */
    int restore(@Param("row") BundleMenuRow row);
    /** 在资源包事务锁内新增首次出现的菜单关系。 */
    int insert(@Param("row") BundleMenuRow row);
    /** 按用户与组织SELF/SUBTREE匹配有效包授权，返回菜单并集。 */
    List<String> effectiveMenuIds(@Param("userId") String userId, @Param("orgIds") List<String> orgIds);
}
