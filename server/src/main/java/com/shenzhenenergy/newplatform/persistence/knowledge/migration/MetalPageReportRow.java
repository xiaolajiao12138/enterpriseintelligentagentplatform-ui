package com.shenzhenenergy.newplatform.persistence.knowledge.migration;

/**
 * 页报告固定列；仅区域证据与图像清单使用动态JSON。
 */
public class MetalPageReportRow {
    public String documentId;
    public long sourceVersion;
    public int pageNumber;
    public String visionModelId;
    public String modelVersion;
    public String promptHash;
    public String resourceId;
    public String fileId;
    public String sourceHash;
    public String originalFilename;
    public int pageCount;
    public String providerModel;
    public String pipelineVersion;
    public String promptVersion;
    public int overviewMaxEdge;
    public int regionDpi;
    public int regionMaxEdge;
    public double overlapRatio;
    public int imagesPerRequest;
    public boolean directText;
    public String reportMarkdown;
    public String reportHash;
    public String validationStatus;
    public String manifestJson;
}
