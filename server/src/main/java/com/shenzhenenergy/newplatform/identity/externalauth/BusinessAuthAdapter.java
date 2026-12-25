package com.shenzhenenergy.newplatform.identity.externalauth;

import com.shenzhenenergy.newplatform.persistence.externalauth.AuthConnectorRow;

/** 一个受审查的业务鉴权实现；复杂签名在这里实现，不执行配置脚本。 */
public interface BusinessAuthAdapter {
    /**
     * 与连接器业务标识一一对应；前端不选择适配器类型。
     */
    String businessCode();
    ExternalAuthResult verify(AuthConnectorRow connector,AuthAttempt attempt,String ticket);
    record AuthAttempt(String entryCode,String requestId) {}
}
