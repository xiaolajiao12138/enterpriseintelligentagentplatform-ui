package com.shenzhenenergy.newplatform.persistence.knowledge.migration;

import com.shenzhenenergy.newplatform.persistence.knowledge.migration.AttachmentRows.Original;
import com.shenzhenenergy.newplatform.persistence.knowledge.migration.AttachmentRows.Source;
import com.shenzhenenergy.newplatform.persistence.knowledge.migration.AttachmentRows.Version;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 仅操作附件迁移的目标、原件、来源和版本；写入由业务台账锁串行。
 */
@Mapper
public interface AttachmentMapper {
    String target(@Param("kind") String kind, @Param("key") String key);

    String cursor(@Param("kind") String kind, @Param("key") String key);

    int advanceCursor(@Param("kind") String kind, @Param("key") String key, @Param("maximum") String maximum);

    int insertTarget(@Param("kind") String kind, @Param("key") String key, @Param("resourceId") String resourceId);

    Original original(@Param("resourceId") String resourceId, @Param("sha256") String sha256, @Param("sizeBytes") long sizeBytes);

    int insertOriginal(Original row);

    int originalDocument(@Param("id") String id, @Param("documentId") String documentId);

    Source source(@Param("resourceId") String resourceId, @Param("sourceKey") String sourceKey);

    int insertSource(Source row);

    int updateSource(Source row);

    Version current(@Param("sourceId") String sourceId);

    int insertVersion(Version row);

    int updateEtag(@Param("sourceId") String sourceId, @Param("revision") long revision, @Param("etag") String etag);

    int updateMarker(@Param("sourceId") String sourceId, @Param("revision") long revision, @Param("marker") String marker);

    int updateJob(@Param("resourceId") String resourceId, @Param("documentId") String documentId,
                  @Param("sourceVersion") long sourceVersion, @Param("jobId") String jobId);

    List<Version> sources(@Param("resourceId") String resourceId, @Param("documentId") String documentId,
                          @Param("sourceVersion") long sourceVersion);

    boolean retiredGlobal(@Param("resourceId") String resourceId, @Param("documentId") String documentId,
                          @Param("sourceVersion") long sourceVersion);
}
