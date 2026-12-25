package com.shenzhenenergy.newplatform.persistence.openapi;
/** Key审计的明确SQL查询条件或投影，不保存任意JSON字段。 */
public final class ApiRequestSummary {
    public long requests;
    public long succeeded;
    public long failed;
    public long denied;
}
