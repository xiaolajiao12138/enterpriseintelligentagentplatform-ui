package com.shenzhenenergy.newplatform.persistence.openapi;
import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
/** Key接口范围，多值字段独立成行并保留顺序及来源元数据。 */
public final class ApiKeyScopeRow extends DomainRow {
    public String keyId;
    public String scopeCode;
    public int ordinal;
}
