package com.shenzhenenergy.newplatform.persistence.assets;

import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** skill_package 固定SQL入口，不接受表名或业务kind。 */
@Mapper
public interface SkillPackageMapper {
    /** 按业务主键读取，包含墓碑供导入和冲突检测。 */
    AssetRows.SkillPackage find(@Param("id") String id);
    /** 插入完整类型行及来源元数据。 */
    int insert(@Param("row") AssetRows.SkillPackage row);
    /** 按row_version执行CAS；不可变版本由AssetData禁止更新。 */
    int update(@Param("row") AssetRows.SkillPackage row,@Param("expectedVersion") long expectedVersion);
    /** 按所属资源查询有效包。 */
    List<AssetRows.SkillPackage> list(@Param("resourceId") String resourceId);
}
