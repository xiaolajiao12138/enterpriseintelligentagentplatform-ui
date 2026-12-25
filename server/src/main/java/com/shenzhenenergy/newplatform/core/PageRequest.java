package com.shenzhenenergy.newplatform.core;

/** 页面查询参数；省略参数时保留既有数组接口，显式分页只限制单次读取规模。 */
public record PageRequest(int page, int pageSize) {
    /** 校验新分页参数，防止非法偏移和无界单页查询。 */
    public PageRequest {
        if (page < 1 || pageSize < 1 || pageSize > 100 || (long) (page - 1) * pageSize > Integer.MAX_VALUE) {
            throw new ApiException(400, "VALIDATION_FAILED", "页码须大于0，每页条数须在1到100之间");
        }
    }

    /** 任一分页参数出现即启用分页，缺省页码为1、每页20条；全省略返回null沿用旧接口。 */
    public static PageRequest optional(Integer page, Integer pageSize) {
        return page == null && pageSize == null ? null : new PageRequest(page == null ? 1 : page, pageSize == null ? 20 : pageSize);
    }

    /** 将从1开始的页码转换为所属Mapper使用的数据库偏移。 */
    public int offset() {
        return (page - 1) * pageSize;
    }
}
