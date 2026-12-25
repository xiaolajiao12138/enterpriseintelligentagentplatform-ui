package com.shenzhenenergy.newplatform.persistence.knowledge;

import com.shenzhenenergy.newplatform.knowledge.KnowledgeStatistics.ChunkCounts;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.ChunkRow;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.DocumentRow;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.DocumentVersionRow;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.GenerationRow;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.JobRow;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.Query;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.StatisticsDocumentRow;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** 每种实体映射固定XML语句，禁止运行时kind或表名路由。 */
@Mapper
public interface KnowledgeMapper {
    /** 查询Document的完整行，调用层判断墓碑。 */
    DocumentRow findDocument(@Param("id") String id);
    /** 按明确列筛选Document有效行。 */
    List<DocumentRow> listDocuments(Query query);

    /**
     * 统计只读取文档和活动代际的元数据。
     */
    List<StatisticsDocumentRow> listStatisticsDocuments(@Param("resourceId") String resourceId);

    /**
     * 按文档和代际聚合活动切片数量。
     */
    List<ChunkCounts> countStatisticsChunks(@Param("resourceId") String resourceId);
    /** 插入Document显式列。 */
    int insertDocument(DocumentRow row);
    /** 通过源版本更新Document，防止丢失并发修改。 */
    int updateDocument(@Param("row") DocumentRow row,@Param("expected") long expected);
    /** 保留Document逻辑墓碑。 */
    int deleteDocument(@Param("id") String id);
    /** 查询DocumentVersion的完整行，调用层判断墓碑。 */
    DocumentVersionRow findDocumentVersion(@Param("id") String id);
    /** 按明确列筛选DocumentVersion有效行。 */
    List<DocumentVersionRow> listDocumentVersions(Query query);
    /** 插入DocumentVersion显式列。 */
    int insertDocumentVersion(DocumentVersionRow row);
    /** 通过源版本更新DocumentVersion，防止丢失并发修改。 */
    int updateDocumentVersion(@Param("row") DocumentVersionRow row,@Param("expected") long expected);
    /** 保留DocumentVersion逻辑墓碑。 */
    int deleteDocumentVersion(@Param("id") String id);
    /** 查询Generation的完整行，调用层判断墓碑。 */
    GenerationRow findGeneration(@Param("id") String id);
    /** 按明确列筛选Generation有效行。 */
    List<GenerationRow> listGenerations(Query query);
    /** 插入Generation显式列。 */
    int insertGeneration(GenerationRow row);
    /** 通过源版本更新Generation，防止丢失并发修改。 */
    int updateGeneration(@Param("row") GenerationRow row,@Param("expected") long expected);
    /** 保留Generation逻辑墓碑。 */
    int deleteGeneration(@Param("id") String id);
    /** 查询Chunk的完整行，调用层判断墓碑。 */
    ChunkRow findChunk(@Param("id") String id);
    /** 按明确列筛选Chunk有效行。 */
    List<ChunkRow> listChunks(Query query);
    /** 插入Chunk显式列。 */
    int insertChunk(ChunkRow row);
    /** 通过源版本更新Chunk，防止丢失并发修改。 */
    int updateChunk(@Param("row") ChunkRow row,@Param("expected") long expected);
    /** 保留Chunk逻辑墓碑。 */
    int deleteChunk(@Param("id") String id);
    /** 查询Job的完整行，调用层判断墓碑。 */
    JobRow findJob(@Param("id") String id);
    /** 按明确列筛选Job有效行。 */
    List<JobRow> listJobs(Query query);
    /** 插入Job显式列。 */
    int insertJob(JobRow row);
    /** 通过源版本更新Job，防止丢失并发修改。 */
    int updateJob(@Param("row") JobRow row,@Param("expected") long expected);
    /** 保留Job逻辑墓碑。 */
    int deleteJob(@Param("id") String id);
    /** 通过固定业务键读取来源版本，保留历史墓碑。 */
    DocumentVersionRow findDocumentVersionByNumber(@Param("documentId") String documentId,@Param("sourceVersion") long sourceVersion);
    /** 历史原ID与当前补建ID不同，明确重键而不丢源ID。 */
    int rekeyDocumentVersion(@Param("oldId") String oldId,@Param("id") String id);
    /** 页面查询在数据库筛选与分页，不影响内部全量读取。 */
    List<DocumentRow> queryDocuments(Query query);
    /** 页面与计数共享同一资源、代际和筛选条件。 */
    long countDocuments(Query query);
    /** 页面查询在数据库筛选与分页，不影响内部全量读取。 */
    List<DocumentVersionRow> queryDocumentVersions(Query query);
    /** 页面与计数共享同一资源、代际和筛选条件。 */
    long countDocumentVersions(Query query);
    /** 页面查询在数据库筛选与分页，不影响内部全量读取。 */
    List<ChunkRow> queryChunks(Query query);
    /** 页面与计数共享同一资源、代际和筛选条件。 */
    long countChunks(Query query);
    /** 页面查询在数据库筛选与分页，不影响内部全量读取。 */
    List<JobRow> queryJobs(Query query);
    /** 页面与计数共享同一资源、代际和筛选条件。 */
    long countJobs(Query query);
}
