package com.shenzhenenergy.newplatform.knowledge;

/**
 * GIMS 项目编码和名称的类型化边界结果。
 */
public record ProjectCode(String code, String name) {
    public ProjectCode {
        if (code == null || code.isBlank()) throw new IllegalArgumentException("项目编码不能为空");
        if (name == null || name.isBlank()) throw new IllegalArgumentException("项目名称不能为空");
        code = code.strip();
        name = name.strip();
    }
}
