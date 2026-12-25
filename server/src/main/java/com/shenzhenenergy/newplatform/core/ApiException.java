package com.shenzhenenergy.newplatform.core;

/** 平台错误携带真实 HTTP 状态和稳定业务错误码。 */
public class ApiException extends RuntimeException {
    private final int status;
    private final String code;
    /** 创建可安全展示的错误，message 不得包含凭证或完整模型内容。 */
    public ApiException(int status, String code, String message) { super(message); this.status=status; this.code=code; }
    /** 返回 HTTP 状态。 */
    public int status() { return status; }
    /** 返回稳定业务码。 */
    public String code() { return code; }
}
