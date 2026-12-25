package com.shenzhenenergy.newplatform.persistence.access;

import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;

/** 资源包菜单成员独立行，不借用功能资源表或通用JSON保存菜单授权。 */
public final class BundleMenuRow extends DomainRow {
    public String bundleId;
    public String menuId;
    public int ordinal;
}
