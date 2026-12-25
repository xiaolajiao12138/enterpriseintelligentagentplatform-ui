package com.shenzhenenergy.newplatform.persistence.operations;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** 治理实体及白名单统计SQL；每个语句都绑定确定的表和列。 */
@Mapper
public interface OperationsMapper {
    /** 读取含墓碑的审计源行，供创建冲突检测及迁移幂等核对。 */
    AuditRow findAudit(String id);
    /** 以SQL筛选和分页读取有效审计。 */
    List<AuditRow> queryAudits(OperationsFilter filter);

    /**
     * 仅读取本页历史发布事件的名称；缺失或重复发布号不产生补全结果。
     */
    List<OperationsData.PublishedAuditTarget> publishedAuditTargets(@Param("versions") List<OperationsData.PublishedAuditRef> versions);
    /** 统计原权限与全部筛选之后的审计总数，不计游标或页面偏移。 */
    long countAudits(OperationsFilter filter);
    /** 链校验按主键游标读取全部事实，包含迁移墓碑。 */
    List<AuditRow> scanAudits(@Param("after") String after, @Param("limit") int limit);
    /** 查询现有纳链事件数量，禁止缺链头后重开链。 */
    long chainedAuditCount();
    /** 插入不可变审计事件。 */
    int insertAudit(AuditRow row);
    /** 读取审计原始组织顺序，迁移墓碑同样保留。 */
    List<AuditOrgRow> auditOrganizations(String id);
    /** 插入一项审计组织事实。 */
    int insertAuditOrganization(AuditOrgRow row);
    /** 识别真实Run，不为诊断执行标识伪造Run。 */
    boolean runExists(String id);
    /** 读取摘要链头，包含墓碑用于冲突检查。 */
    AuditHeadRow findAuditHead(String id);
    /** 列出有效摘要链头。 */
    List<AuditHeadRow> listAuditHeads();
    /** 创建首次链头。 */
    int insertAuditHead(AuditHeadRow row);
    /** CAS推进链头。 */
    int updateAuditHead(@Param("row") AuditHeadRow row, @Param("expected") long expected);
    /** 读取保留策略。 */
    RetentionPolicyRow findRetentionPolicy(String id);
    /** 列出有效保留策略。 */
    List<RetentionPolicyRow> listRetentionPolicies();
    /** 创建保留策略。 */
    int insertRetentionPolicy(RetentionPolicyRow row);
    /** CAS替换保留策略。 */
    int updateRetentionPolicy(@Param("row") RetentionPolicyRow row, @Param("expected") long expected);
    /** 按明确实体软删除策略。 */
    int deleteRetentionPolicy(String id);
    /** 读取归档清单。 */
    ArchiveRow findArchive(String id);
    /** 以主键游标分批读取有效归档清单。 */
    List<ArchiveRow> pageArchives(@Param("after") String after, @Param("limit") int limit);
    /** 按归档时间及主键稳定分页读取有效归档清单。 */
    List<ArchiveRow> queryArchivePage(@Param("limit") int limit, @Param("offset") int offset);
    /** 统计有效归档清单总数。 */
    long countArchives();
    /** 创建归档清单，不保存源正文。 */
    int insertArchive(ArchiveRow row);
    /** CAS推进清单状态。 */
    int updateArchive(@Param("row") ArchiveRow row, @Param("expected") long expected);
    /** 仅软删除清单，不删除原数据或文件。 */
    int deleteArchive(String id);
    /** 按用户、组织、资源及时间分页读取运行元信息。 */
    List<TraceRow> queryTraces(OperationsFilter filter);
    /** 使用与运行元数据页面相同的权限和筛选条件计数。 */
    long countTraces(OperationsFilter filter);
    /** 查询运行在调用时记录的组织事实。 */
    List<String> runOrganizations(String id);
    /** 判断运行是否有计量快照，即使该快照组织数组为空。 */
    boolean runHasUsage(String id);
    /** 仅无调用快照时读取当前组织，保持原查询口径。 */
    List<String> userOrganizations(String id);
    /** 按条件分页查询计量元数据。 */
    List<UsageRow> queryUsage(OperationsFilter filter);
    /** 直接对调用主表统计同条件总数，不按组织关系重复计数。 */
    long countUsage(OperationsFilter filter);
    /** 读取一项调用的组织快照。 */
    List<String> callOrganizations(String id);
    /** 直接按调用主表汇总，独立于列表分页。 */
    UsageAggregateRow usageSummary(OperationsFilter filter);
    /** 按UTC自然日聚合调用主表。 */
    List<UsageAggregateRow> usageTrend(OperationsFilter filter);
    /** 按模型汇总前20项。 */
    List<UsageAggregateRow> usageRanking(OperationsFilter filter);
}
