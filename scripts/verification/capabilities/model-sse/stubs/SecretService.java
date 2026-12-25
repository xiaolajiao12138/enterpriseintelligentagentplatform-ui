package com.shenzhenenergy.newplatform.core;
/** 仅合成回环凭证；不读取数据库或私有配置。 */
public class SecretService {
    public String resolve(String reference) { return "synthetic-loopback-only"; }
}
