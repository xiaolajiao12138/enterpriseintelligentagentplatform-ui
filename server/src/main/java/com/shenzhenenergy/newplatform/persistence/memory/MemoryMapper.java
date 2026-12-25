package com.shenzhenenergy.newplatform.persistence.memory;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
/** 记忆及向量任务的专用 SQL 接口；每个方法绑定固定实体表。 */
@Mapper
public interface MemoryMapper {
    /** 按主键读取，包括迁移和冲突检查所需墓碑。 */
    MemoryRow findMemory(@Param("id") String id);
    /** 查询有效的明确实体。 */
    List<MemoryRow> listMemories();
    /** 创建结构化行，不覆盖现有主键。 */
    int insertMemory(MemoryRow row);
    /** 以原版本条件更新，返回受影响行数。 */
    int updateMemory(@Param("row") MemoryRow row,@Param("expectedVersion") long expectedVersion);
    /** 按主键读取，包括迁移和冲突检查所需墓碑。 */
    MemoryAuditRow findMemoryAudit(@Param("id") String id);
    /** 查询有效的明确实体。 */
    List<MemoryAuditRow> listMemoryAudits();
    /** 创建结构化行，不覆盖现有主键。 */
    int insertMemoryAudit(MemoryAuditRow row);
    /** 以原版本条件更新，返回受影响行数。 */
    int updateMemoryAudit(@Param("row") MemoryAuditRow row,@Param("expectedVersion") long expectedVersion);
    /** 按主键读取，包括迁移和冲突检查所需墓碑。 */
    MemoryVectorJobRow findMemoryVectorJob(@Param("id") String id);
    /** 查询有效的明确实体。 */
    List<MemoryVectorJobRow> listMemoryVectorJobs();
    /** 创建结构化行，不覆盖现有主键。 */
    int insertMemoryVectorJob(MemoryVectorJobRow row);
    /** 以原版本条件更新，返回受影响行数。 */
    int updateMemoryVectorJob(@Param("row") MemoryVectorJobRow row,@Param("expectedVersion") long expectedVersion);
    // 专用业务查询在下方补充。
    /** 按本人及业务状态查询记忆。 */
    List<MemoryRow> listMemoriesByOwner(@Param("ownerId") String ownerId,@Param("indexedOnly") boolean indexedOnly);
    /** 查询本人任务，不加载其他用户任务。 */
    List<MemoryVectorJobRow> listMemoryVectorJobsByOwner(@Param("ownerId") String ownerId);
    /** 查询指定记忆的向量落点及未完成任务。 */
    List<MemoryVectorJobRow> listMemoryVectorJobsByMemory(@Param("memoryId") String memoryId);
    /** 仅扫描到期队列或失败任务。 */
    List<MemoryVectorJobRow> listDueMemoryVectorJobs(@Param("now") java.sql.Timestamp now);
    /** 启动仅恢复中断的运行任务。 */
    List<MemoryVectorJobRow> listRunningMemoryVectorJobs();
    /** 查询记忆审计，不包含正文。 */
    List<MemoryAuditRow> listMemoryAuditsByMemory(@Param("memoryId") String memoryId);
    /** 标签仅以专用关系行存储。 */
    List<MemoryTagRow> listMemoryTags(@Param("memoryId") String memoryId);
    /** 按数组位置查询标签及墓碑，允许相同标签值出现在不同位置。 */
    MemoryTagRow findMemoryTag(@Param("memoryId") String memoryId,@Param("ordinal") int ordinal);
    /** 新增标签及其来源时间。 */
    int insertMemoryTag(MemoryTagRow row);
    /** 以位置与版本保护更新标签值和状态。 */
    int updateMemoryTag(@Param("row") MemoryTagRow row,@Param("expectedVersion") long expectedVersion);
    /** 显式遗忘必须擦除正文以外的所有标签内容。 */
    int eraseMemoryTags(@Param("memoryId") String memoryId);
    /** 页面过滤只参与列表SQL，不改变文件生命周期或记忆向量处理。 */
    class CatalogQuery {
        public String ownerId;
        public String q;
        public String status;
        public String kind;
        public String tag;
        public String directoryPath;
        public com.shenzhenenergy.newplatform.core.PageRequest page;
    }
    /** 在数据库应用权限和筛选后读取页面记录。 */
    List<MemoryRow> queryMemories(CatalogQuery query);
    /** 与页面SQL共用过滤条件计数。 */
    long countMemories(CatalogQuery query);
    /** 在数据库应用权限和筛选后读取页面记录。 */
    List<MemoryVectorJobRow> queryMemoryJobs(CatalogQuery query);
    /** 与页面SQL共用过滤条件计数。 */
    long countMemoryJobs(CatalogQuery query);
}
