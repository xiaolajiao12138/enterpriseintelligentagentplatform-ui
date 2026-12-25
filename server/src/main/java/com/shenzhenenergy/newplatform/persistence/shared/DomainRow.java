package com.shenzhenenergy.newplatform.persistence.shared;

import java.sql.Timestamp;

/** 领域行共用的持久化元数据；业务字段由各类型行显式声明，不保存通用payload。 */
public class DomainRow {
    public String id;
    public long version;
    public String statusCd;
    public Timestamp createdAt;
    public Timestamp updatedAt;
}
