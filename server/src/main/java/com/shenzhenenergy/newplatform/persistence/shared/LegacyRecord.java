package com.shenzhenenergy.newplatform.persistence.shared;

import java.time.Instant;
import java.util.Map;

/** 一次性迁移源记录；类型标识只在离线迁移中分流，不作为在线数据访问协议。 */
public record LegacyRecord(String kind,String id,String ownerId,String resourceId,Map<String,Object> data,
                           long version,String statusCd,Instant createdAt,Instant updatedAt) {}
