package com.shenzhenenergy.newplatform.persistence.access;

/**
 * 同一SQL快照的包主行、资源或菜单项，不读取配置或正文。
 */
public final class BundleAuditResourceRow {
    public String bundleId;
    public String bundleName;
    public long bundleVersion;
    public String memberKind;
    public String id;
    public String type;
    public String name;
    public boolean active;
}
