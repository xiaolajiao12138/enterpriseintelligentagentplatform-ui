package com.shenzhenenergy.newplatform.persistence.assets;

import com.shenzhenenergy.newplatform.core.RecordDocument;
import java.util.Optional;

/** 资源目录单项及按原版本查找规则解析出的当前发布投影。 */
public record ResourceListEntry(RecordDocument resource, Optional<RecordDocument> published) {}
