package com.shenzhenenergy.newplatform.core;

import java.util.Map;

/** 带独立所有者、资源关联和并发版本的领域投影；data 不接受任意外部命名空间。 */
public record RecordDocument(String kind,String id,String ownerId,String resourceId,Map<String,Object> data,long version,String createdAt,String updatedAt) {}
