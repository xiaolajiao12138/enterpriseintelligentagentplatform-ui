package com.shenzhenenergy.newplatform.core;

import java.util.List;

/** 页面集合的强类型投影；总数在应用原有权限与筛选之后计算。 */
public record PageResult<T>(List<T> items, long total, int page, int pageSize, long totalPages) {
    /** 组装由数据库读取的一页记录及同条件总数，不在此截取全量集合。 */
    public static <T> PageResult<T> of(PageRequest request, List<T> items, long total) {
        return new PageResult<>(List.copyOf(items), total, request.page(), request.pageSize(),
                total == 0 ? 0 : (total - 1) / request.pageSize() + 1);
    }
}
