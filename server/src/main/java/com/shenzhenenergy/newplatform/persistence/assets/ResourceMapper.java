package com.shenzhenenergy.newplatform.persistence.assets;

import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** asset_resource 固定SQL入口，不接受表名或业务kind。 */
@Mapper
public interface ResourceMapper {
    /** 按业务主键读取，包含墓碑供导入和冲突检测。 */
    AssetRows.Resource find(@Param("id") String id);
    /** 插入完整类型行及来源元数据。 */
    int insert(@Param("row") AssetRows.Resource row);
    /** 按row_version执行CAS；不可变版本由AssetData禁止更新。 */
    int update(@Param("row") AssetRows.Resource row,@Param("expectedVersion") long expectedVersion);
    /** 在SQL过滤类型、维护方与ID范围后分页；null ID范围表示不限制，空范围返回空。 */
    List<AssetRows.Resource> list(@Param("type") String type,@Param("ownerId") String ownerId,@Param("ids") List<String> ids,@Param("offset") int offset,@Param("limit") int limit);
    /** 离线迁移后核对发布指针，包含墓碑。 */
    List<AssetRows.Resource> importedResources();
}
