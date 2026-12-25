package com.shenzhenenergy.newplatform.persistence.assets;

import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** asset_revision 固定SQL入口，不接受表名或业务kind。 */
@Mapper
public interface RevisionMapper {
    /** 按业务主键读取，包含墓碑供导入和冲突检测。 */
    AssetRows.Revision find(@Param("id") String id);
    /** 插入完整类型行及来源元数据。 */
    int insert(@Param("row") AssetRows.Revision row);
    /** 按row_version执行CAS；不可变版本由AssetData禁止更新。 */
    int update(@Param("row") AssetRows.Revision row,@Param("expectedVersion") long expectedVersion);
    /** 按资源、版本种类查询；历史列表不读取其他资源。 */
    List<AssetRows.Revision> list(@Param("resourceId") String resourceId,@Param("kind") String kind);
    /** 统计已核验VIEW权限资源的有效发布历史，不包含草稿或执行快照。 */
    long countPublished(@Param("resourceId") String resourceId);
    /** 按发布号降序及固定次序读取历史页，分页前已在服务层检查VIEW。 */
    List<AssetRows.Revision> pagePublished(@Param("resourceId") String resourceId,@Param("offset") int offset,@Param("limit") int limit);
    /** 读取唯一当前草稿。 */
    AssetRows.Revision draft(@Param("resourceId") String resourceId);
    /** 仅供墓碑目录历史投影读取导入时保留的已删除草稿。 */
    AssetRows.Revision deletedDraft(@Param("resourceId") String resourceId);
    /** 固定发布号读取兼容旧resourceVersion ID。 */
    AssetRows.Revision published(@Param("resourceId") String resourceId,@Param("number") long number);
    /** 只供离线引用回填，允许定位旧删除版本。 */
    AssetRows.Revision importedPublished(@Param("resourceId") String resourceId,@Param("number") long number);
    /** 离线回填后核对摘要，包含墓碑。 */
    List<AssetRows.Revision> importedRevisions();
    /** 批量读取指定精确版本ID，包含墓碑和草稿以维持精确ID优先语义。 */
    List<AssetRows.Revision> findAll(@Param("ids") List<String> ids);
    /** 批量读取本次有效资源的当前草稿，空集合不扩大查询范围。 */
    List<AssetRows.Revision> drafts(@Param("resourceIds") List<String> resourceIds);
    /** 仅为精确ID不存在的资源按发布号回退，允许版本0。 */
    List<AssetRows.Revision> publishedForResources(@Param("versions") Map<String,Long> versions);
}
