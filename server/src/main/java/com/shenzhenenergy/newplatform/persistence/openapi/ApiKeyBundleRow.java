package com.shenzhenenergy.newplatform.persistence.openapi;
import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
/** Key资源包绑定，多值字段独立成行并保留顺序及来源元数据。 */
public final class ApiKeyBundleRow extends DomainRow {
    public String keyId;
    public String bundleId;
    public int ordinal;
}
