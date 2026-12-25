package com.shenzhenenergy.newplatform.integration.gims.common.investment;

/**
 * 获取用户名下项目编码接口入参，对应投资发展平台 PermissionLogicParamStructure。
 */
public class PermissionLogicParamStructure {

    /**
     * 境外项目权限范围，沿用当前系统默认值。
     */
    public static final String ENUM_ITEM_OVERSEAS_PROJECT = "0";

    /**
     * 国内项目权限范围。
     */
    public static final String ENUM_ITEM_DOMESTIC_PROJECT = "1";

    /**
     * 轻资产项目权限范围。
     */
    public static final String ENUM_ITEM_LIGHT_ASSET = "2";

    /**
     * 权限枚举项：0 境外项目、1 国内项目、2 轻资产项目。
     */
    public String enumItem = ENUM_ITEM_OVERSEAS_PROJECT;

    /**
     * 用户 userName。
     */
    public String userName;
}
