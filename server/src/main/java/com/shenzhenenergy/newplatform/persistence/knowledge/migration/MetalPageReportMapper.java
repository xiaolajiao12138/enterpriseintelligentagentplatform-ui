package com.shenzhenenergy.newplatform.persistence.knowledge.migration;

import org.apache.ibatis.annotations.Mapper;

/**
 * 页报告按文档版本、页号、模型版本和提示词摘要查询；不依赖知识服务。
 */
@Mapper
public interface MetalPageReportMapper {
    MetalPageReportRow find(MetalPageReportRow key);

    int insert(MetalPageReportRow row);

    int replaceInvalid(MetalPageReportRow row);
}
