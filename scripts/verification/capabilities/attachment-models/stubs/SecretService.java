package com.shenzhenenergy.newplatform.core;

/** 仅合成凭证；空引用与生产语义一致，不读取配置或数据库。 */
public class SecretService {
    public String resolve(String reference) { return reference == null || reference.isBlank() ? "" : "ordinary-database-key"; }
}
