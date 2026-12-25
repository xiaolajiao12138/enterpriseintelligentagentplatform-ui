package com.shenzhenenergy.newplatform.migration;

/** 迁移只向控制台和账本输出稳定错误码，不透传可能包含payload的异常消息。 */
public final class MigrationFailure extends RuntimeException {
    private final String code;

    /** 用不含业务正文的固定错误码中止当前阶段。 */
    public MigrationFailure(String code) { super(code); this.code = code; }

    /** 返回可安全记录的迁移错误码。 */
    public String code() { return code; }
}
