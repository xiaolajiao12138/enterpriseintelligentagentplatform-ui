package com.shenzhenenergy.newplatform.persistence.shared;

import java.util.Set;

/** 各领域提供可核对的旧数据导入入口，在线业务不依赖此接口。 */
public interface LegacyImportHandler {
    /** 返回本领域能无损转换的旧记录类别。 */
    Set<String> kinds();
    /** 导入明确类别的完整源记录，保留版本、时间与逻辑删除状态。 */
    void importRecord(LegacyRecord source);
}
