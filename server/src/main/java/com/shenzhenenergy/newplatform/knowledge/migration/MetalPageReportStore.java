package com.shenzhenenergy.newplatform.knowledge.migration;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.knowledge.metal.MetalDrawingParser.Evidence;
import com.shenzhenenergy.newplatform.knowledge.metal.MetalDrawingParser.ImageReference;
import com.shenzhenenergy.newplatform.knowledge.metal.MetalDrawingParser.PageReport;
import com.shenzhenenergy.newplatform.knowledge.metal.MetalDrawingParser.PageReportStore;
import com.shenzhenenergy.newplatform.knowledge.metal.MetalDrawingParser.Rendering;
import com.shenzhenenergy.newplatform.knowledge.metal.MetalDrawingParser.ReportKey;
import com.shenzhenenergy.newplatform.knowledge.metal.MetalDrawingParser.Source;
import com.shenzhenenergy.newplatform.persistence.knowledge.migration.MetalPageReportMapper;
import com.shenzhenenergy.newplatform.persistence.knowledge.migration.MetalPageReportRow;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 完整识读报告独立短事务落库；重建向量复用原报告，不重发已完成页的模型请求。
 */
@Component
public class MetalPageReportStore implements PageReportStore {
    private final MetalPageReportMapper mapper;
    private final PersistenceSupport support;

    public MetalPageReportStore(MetalPageReportMapper mapper, PersistenceSupport support) {
        this.mapper = mapper;
        this.support = support;
    }

    @Override
    public Optional<PageReport> find(ReportKey key) {
        return Optional.ofNullable(mapper.find(key(key))).map(this::report);
    }

    @Override
    public void save(PageReport report) {
        ReportKey key = report.key();
        support.locked("metal-page:" + key.source().documentId() + ":" + key.source().sourceVersion() + ":"
                + key.pageNumber() + ":" + key.visionModelId() + ":" + key.modelVersion() + ":" + key.promptHash(), () -> {
            MetalPageReportRow existing = mapper.find(key(key));
            if (existing != null) {
                PageReport previous = report(existing);
                if (report.equals(previous)) return null;
                if (!key.equals(previous.key()) || !"INVALID_OUTPUT".equals(previous.validationStatus()))
                    throw new ApiException(409, "METAL_REPORT_CONFLICT", "同一来源页和识读版本已保存不同报告");
            }
            MetalPageReportRow row = key(key);
            row.originalFilename = report.originalFilename();
            row.pageCount = report.pageCount();
            row.providerModel = report.providerModel();
            row.pipelineVersion = report.pipelineVersion();
            row.promptVersion = report.promptVersion();
            row.overviewMaxEdge = report.rendering().overviewMaxEdge();
            row.regionDpi = report.rendering().regionDpi();
            row.regionMaxEdge = report.rendering().regionMaxEdge();
            row.overlapRatio = report.rendering().overlapRatio();
            row.imagesPerRequest = report.rendering().imagesPerRequest();
            row.directText = report.directText();
            row.reportMarkdown = report.markdown();
            row.reportHash = report.reportHash();
            row.validationStatus = report.validationStatus();
            row.manifestJson = support.json(Map.of("evidence", report.evidence(), "images", report.images()));
            support.changed(existing == null ? mapper.insert(row) : mapper.replaceInvalid(row));
            return null;
        });
    }

    private MetalPageReportRow key(ReportKey key) {
        var row = new MetalPageReportRow();
        row.resourceId = key.source().resourceId();
        row.documentId = key.source().documentId();
        row.fileId = key.source().fileId();
        row.sourceVersion = key.source().sourceVersion();
        row.sourceHash = key.source().sourceHash();
        row.pageNumber = key.pageNumber();
        row.visionModelId = key.visionModelId();
        row.modelVersion = key.modelVersion();
        row.promptHash = key.promptHash();
        return row;
    }

    private PageReport report(MetalPageReportRow row) {
        Source source = new Source(row.resourceId, row.documentId, row.fileId, row.sourceVersion, row.sourceHash);
        ReportKey key = new ReportKey(source, row.pageNumber, row.visionModelId, row.modelVersion, row.promptHash);
        Rendering rendering = new Rendering(row.overviewMaxEdge, row.regionDpi, row.regionMaxEdge, row.overlapRatio, row.imagesPerRequest);
        Map<String, Object> manifest = support.object(row.manifestJson);
        List<Evidence> evidence = ((List<?>) manifest.getOrDefault("evidence", List.of())).stream()
                .map(value -> support.convert(value, Evidence.class)).toList();
        List<ImageReference> images = ((List<?>) manifest.getOrDefault("images", List.of())).stream()
                .map(value -> support.convert(value, ImageReference.class)).toList();
        return new PageReport(key, row.originalFilename, row.pageCount, row.providerModel, row.pipelineVersion,
                row.promptVersion, rendering, row.directText, row.reportMarkdown, row.reportHash, row.validationStatus, evidence, images);
    }
}
