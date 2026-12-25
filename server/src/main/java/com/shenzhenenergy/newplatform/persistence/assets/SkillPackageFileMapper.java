package com.shenzhenenergy.newplatform.persistence.assets;

import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** skill_package_file 固定SQL入口，不接受表名或业务kind。 */
@Mapper
public interface SkillPackageFileMapper {
    /** 按业务主键读取，包含墓碑供导入和冲突检测。 */
    AssetRows.SkillPackageFile find(@Param("packageId") String packageId, @Param("relativePath") String relativePath);
    /** 插入完整类型行及来源元数据。 */
    int insert(@Param("row") AssetRows.SkillPackageFile row);
    /** 按row_version执行CAS；不可变版本由AssetData禁止更新。 */
    int update(@Param("row") AssetRows.SkillPackageFile row,@Param("expectedVersion") long expectedVersion);
    /** 按父实体读取有序有效关系。 */
    List<AssetRows.SkillPackageFile> list(@Param("parentId") String parentId);
    /** 仅供墓碑父实体的历史投影读取已删除关系，在线有效列表不变。 */
    List<AssetRows.SkillPackageFile> deleted(@Param("parentId") String parentId);
    /** 草稿关系显式移除保留墓碑；不可变revision不会调用。 */
    int retire(@Param("parentId") String parentId);
}
