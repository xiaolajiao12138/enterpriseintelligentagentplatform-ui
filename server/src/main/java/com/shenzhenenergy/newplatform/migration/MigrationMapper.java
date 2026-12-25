package com.shenzhenenergy.newplatform.migration;

import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 离线账本与封闭目标白名单核对SQL；不提供在线业务CRUD。 */
@Mapper
public interface MigrationMapper {
    /** 枚举目标schema现有表，用于建表前只读预检。 */
    List<String> tables(@Param("targetSchema") String targetSchema);
    /** 获取目标业务表的真实主键，缺主键时禁止生成不可靠映射。 */
    List<MigrationRows.PrimaryKey> primaryKeys(@Param("targetSchema") String targetSchema);
    /** 对严格白名单表返回主键和摘要；keyExpression由已校验的主键列生成。 */
    List<MigrationRows.Fingerprint> fingerprints(@Param("targetSchema") String targetSchema,
            @Param("table") String table, @Param("keyExpression") String keyExpression);
    /** 串行同一源/目标迁移，锁随短事务自动释放。 */
    void lock(@Param("key") long key);
    /** 每kind事务锁定目标业务表，阻止并发写入破坏指纹。 */
    void lockTargets(@Param("qualifiedTables") String qualifiedTables);
    /** 获取这个源schema已建立的唯一迁移批次。 */
    MigrationRows.Batch batch(@Param("sourceSchema") String sourceSchema, @Param("targetSchema") String targetSchema);
    /** 首次建立批次，只保存来源身份、分类计数与摘要。 */
    void insertBatch(@Param("row") MigrationRows.Batch row);
    /** 每kind成功时与逐源账本一起原子提交目标摘要。 */
    void checkpoint(@Param("batchId") String batchId, @Param("targetHash") String targetHash,
            @Param("batchStatus") String batchStatus, @Param("errorCode") String errorCode);
    /** 读取已完成逐源映射，失败记录不当作已迁移。 */
    List<MigrationRows.Item> completedSources(@Param("batchId") String batchId);
    /** 查询已成功提交kind，空类别也保留显式水位。 */
    List<String> completedKinds(@Param("batchId") String batchId);
    /** 读取kind级派生行映射，验证其目标主键仍然存在。 */
    List<MigrationRows.Item> targetItems(@Param("batchId") String batchId);
    /** 记录逐源主表定位、kind派生目标标识或安全失败信息。 */
    void insertItem(@Param("row") MigrationRows.Item row);
}
