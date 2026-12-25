package com.shenzhenenergy.newplatform.persistence.externalauth;

import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;

/**
 * 数据库登记的业务标识目录；没有前台新增入口。
 */
public final class BusinessSystemRow extends DomainRow {
    public String name;
    /**
     * 查询投影：该业务是否已有连接器。
     */
    public boolean configured;
}
