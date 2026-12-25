package com.shenzhenenergy.newplatform.persistence.runtime;

import com.shenzhenenergy.newplatform.persistence.runtime.SessionShareRows.ShareRow;
import java.sql.Timestamp;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 会话分享专用 SQL 接口，逐条消息不通过通用 JSON 存储。 */
@Mapper
public interface SessionShareMapper {
    /** 按分享 ID 读取元数据与墓碑，供所有者撤销且不依赖源会话仍可见。 */
    ShareRow findShare(@Param("id") String id);
    /** 单次关联查询读取有效分享及消息，同时要求源会话未被删除。 */
    ShareRow findSnapshot(@Param("id") String id);
    /** 保存服务端生成的分享令牌与创建时标题。 */
    int insertShare(@Param("row") ShareRow row);
    /** 以单条语句复制指定本人会话当前的用户和助手文本，返回冻结消息数。 */
    int insertSnapshotMessages(@Param("share") String share,@Param("session") String session,
            @Param("owner") String owner,@Param("now") Timestamp now);
    /** 新建替代分享前逻辑删除该会话旧有效分享的全部消息。 */
    int revokeMessagesBySession(@Param("session") String session,@Param("now") Timestamp now);
    /** 新建替代分享前撤销旧有效分享，保留元数据与撤销时间。 */
    int revokeBySession(@Param("session") String session,@Param("now") Timestamp now);
    /** 显式撤销单个分享时逻辑删除快照消息，保留审计墓碑。 */
    int revokeMessages(@Param("id") String id,@Param("now") Timestamp now);
    /** 显式撤销单个有效分享，返回更新行数用于事务内校验。 */
    int revokeShare(@Param("id") String id,@Param("now") Timestamp now);
}
