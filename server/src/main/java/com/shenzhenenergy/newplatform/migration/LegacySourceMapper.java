package com.shenzhenenergy.newplatform.migration;

import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 专用只读源Mapper；旧platform_record不会进入任何在线业务存储。 */
@Mapper
public interface LegacySourceMapper {
    /** 核对实际数据库版本及目标search_path，返回无凭证身份。 */
    MigrationRows.DatabaseIdentity identity();

    /** 读取源库实际类别，未知类别必须阻止迁移。 */
    List<String> kinds(@Param("sourceSchema") String sourceSchema);

    /** 按固定类别和C排序ID游标分页读取全量源记录，包括墓碑。 */
    List<MigrationRows.Source> page(@Param("sourceSchema") String sourceSchema, @Param("kind") String kind,
                                    @Param("afterId") String afterId, @Param("limit") int limit);
}
