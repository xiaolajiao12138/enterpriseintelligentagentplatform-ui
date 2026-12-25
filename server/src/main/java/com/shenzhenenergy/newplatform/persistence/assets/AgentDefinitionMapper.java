package com.shenzhenenergy.newplatform.persistence.assets;

import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** agent_definition 固定SQL入口，不接受表名或业务kind。 */
@Mapper
public interface AgentDefinitionMapper {
    /** 按业务主键读取，包含墓碑供导入和冲突检测。 */
    AssetRows.AgentDefinition find(@Param("revisionId") String revisionId);
    /** 插入完整类型行及来源元数据。 */
    int insert(@Param("row") AssetRows.AgentDefinition row);
    /** 按row_version执行CAS；不可变版本由AssetData禁止更新。 */
    int update(@Param("row") AssetRows.AgentDefinition row,@Param("expectedVersion") long expectedVersion);
    /** 按本次版本ID批量读取类型定义，保留find包含墓碑的投影语义。 */
    List<AssetRows.AgentDefinition> findForRevisions(@Param("revisionIds") List<String> revisionIds);
    /** 判断有效Agent版本是否仍引用指定头像文件。 */
    long countAvatarReferences(@Param("fileId") String fileId);
}
