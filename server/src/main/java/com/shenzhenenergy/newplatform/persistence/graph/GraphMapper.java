package com.shenzhenenergy.newplatform.persistence.graph;

import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import com.shenzhenenergy.newplatform.persistence.graph.GraphRows.*;

/** 每种实体映射固定XML语句，禁止运行时kind或表名路由。 */
@Mapper
public interface GraphMapper {
    /** 合并实体及关系归档版本，在来源授权筛选后统一分页。 */
    List<VersionRef> queryGraphVersions(Query query);
    /** 与版本页面共用相同图谱、来源授权和关键词条件。 */
    long countGraphVersions(Query query);
    /** 查询Source的完整行，调用层判断墓碑。 */
    SourceRow findSource(@Param("id") String id);
    /** 按明确列筛选Source有效行。 */
    List<SourceRow> listSources(Query query);
    /** 插入Source显式列。 */
    int insertSource(SourceRow row);
    /** 通过源版本更新Source，防止丢失并发修改。 */
    int updateSource(@Param("row") SourceRow row,@Param("expected") long expected);
    /** 保留Source逻辑墓碑。 */
    int deleteSource(@Param("id") String id);
    /** 查询Snapshot的完整行，调用层判断墓碑。 */
    SnapshotRow findSnapshot(@Param("id") String id);
    /** 按明确列筛选Snapshot有效行。 */
    List<SnapshotRow> listSnapshots(Query query);
    /** 插入Snapshot显式列。 */
    int insertSnapshot(SnapshotRow row);
    /** 通过源版本更新Snapshot，防止丢失并发修改。 */
    int updateSnapshot(@Param("row") SnapshotRow row,@Param("expected") long expected);
    /** 保留Snapshot逻辑墓碑。 */
    int deleteSnapshot(@Param("id") String id);
    /** 查询Extraction的完整行，调用层判断墓碑。 */
    ExtractionRow findExtraction(@Param("id") String id);
    /** 按明确列筛选Extraction有效行。 */
    List<ExtractionRow> listExtractions(Query query);
    /** 插入Extraction显式列。 */
    int insertExtraction(ExtractionRow row);
    /** 通过源版本更新Extraction，防止丢失并发修改。 */
    int updateExtraction(@Param("row") ExtractionRow row,@Param("expected") long expected);
    /** 保留Extraction逻辑墓碑。 */
    int deleteExtraction(@Param("id") String id);
    /** 查询Entity的完整行，调用层判断墓碑。 */
    EntityRow findEntity(@Param("id") String id);
    /** 按明确列筛选Entity有效行。 */
    List<EntityRow> listEntitys(Query query);
    /** 插入Entity显式列。 */
    int insertEntity(EntityRow row);
    /** 通过源版本更新Entity，防止丢失并发修改。 */
    int updateEntity(@Param("row") EntityRow row,@Param("expected") long expected);
    /** 保留Entity逻辑墓碑。 */
    int deleteEntity(@Param("id") String id);
    /** 查询EntityVersion的完整行，调用层判断墓碑。 */
    EntityVersionRow findEntityVersion(@Param("id") String id);
    /** 按明确列筛选EntityVersion有效行。 */
    List<EntityVersionRow> listEntityVersions(Query query);
    /** 插入EntityVersion显式列。 */
    int insertEntityVersion(EntityVersionRow row);
    /** 通过源版本更新EntityVersion，防止丢失并发修改。 */
    int updateEntityVersion(@Param("row") EntityVersionRow row,@Param("expected") long expected);
    /** 保留EntityVersion逻辑墓碑。 */
    int deleteEntityVersion(@Param("id") String id);
    /** 查询Relation的完整行，调用层判断墓碑。 */
    RelationRow findRelation(@Param("id") String id);
    /** 按明确列筛选Relation有效行。 */
    List<RelationRow> listRelations(Query query);
    /** 插入Relation显式列。 */
    int insertRelation(RelationRow row);
    /** 通过源版本更新Relation，防止丢失并发修改。 */
    int updateRelation(@Param("row") RelationRow row,@Param("expected") long expected);
    /** 保留Relation逻辑墓碑。 */
    int deleteRelation(@Param("id") String id);
    /** 查询RelationVersion的完整行，调用层判断墓碑。 */
    RelationVersionRow findRelationVersion(@Param("id") String id);
    /** 按明确列筛选RelationVersion有效行。 */
    List<RelationVersionRow> listRelationVersions(Query query);
    /** 插入RelationVersion显式列。 */
    int insertRelationVersion(RelationVersionRow row);
    /** 通过源版本更新RelationVersion，防止丢失并发修改。 */
    int updateRelationVersion(@Param("row") RelationVersionRow row,@Param("expected") long expected);
    /** 保留RelationVersion逻辑墓碑。 */
    int deleteRelationVersion(@Param("id") String id);
    /** 查询EntitySource的完整行，调用层判断墓碑。 */
    EntitySourceRow findEntitySource(@Param("id") String id);
    /** 按明确列筛选EntitySource有效行。 */
    List<EntitySourceRow> listEntitySources(Query query);
    /** 插入EntitySource显式列。 */
    int insertEntitySource(EntitySourceRow row);
    /** 通过源版本更新EntitySource，防止丢失并发修改。 */
    int updateEntitySource(@Param("row") EntitySourceRow row,@Param("expected") long expected);
    /** 保留EntitySource逻辑墓碑。 */
    int deleteEntitySource(@Param("id") String id);
    /** 查询RelationSource的完整行，调用层判断墓碑。 */
    RelationSourceRow findRelationSource(@Param("id") String id);
    /** 按明确列筛选RelationSource有效行。 */
    List<RelationSourceRow> listRelationSources(Query query);
    /** 插入RelationSource显式列。 */
    int insertRelationSource(RelationSourceRow row);
    /** 通过源版本更新RelationSource，防止丢失并发修改。 */
    int updateRelationSource(@Param("row") RelationSourceRow row,@Param("expected") long expected);
    /** 保留RelationSource逻辑墓碑。 */
    int deleteRelationSource(@Param("id") String id);
    /** 查询ExtractionSource的完整行，调用层判断墓碑。 */
    ExtractionSourceRow findExtractionSource(@Param("id") String id);
    /** 按明确列筛选ExtractionSource有效行。 */
    List<ExtractionSourceRow> listExtractionSources(Query query);
    /** 插入ExtractionSource显式列。 */
    int insertExtractionSource(ExtractionSourceRow row);
    /** 通过源版本更新ExtractionSource，防止丢失并发修改。 */
    int updateExtractionSource(@Param("row") ExtractionSourceRow row,@Param("expected") long expected);
    /** 保留ExtractionSource逻辑墓碑。 */
    int deleteExtractionSource(@Param("id") String id);
    /** 通过对象及业务版本读取快照，包含墓碑。 */
    EntityVersionRow findEntityVersionByNumber(@Param("objectId") String objectId,@Param("versionNo") long versionNo);
    /** 历史原ID优先于补齐当前版本时的派生ID。 */
    int rekeyEntityVersion(@Param("oldId") String oldId,@Param("id") String id);
    /** 通过对象及业务版本读取快照，包含墓碑。 */
    RelationVersionRow findRelationVersionByNumber(@Param("objectId") String objectId,@Param("versionNo") long versionNo);
    /** 历史原ID优先于补齐当前版本时的派生ID。 */
    int rekeyRelationVersion(@Param("oldId") String oldId,@Param("id") String id);
}
